# frozen_string_literal: true

require "faraday"
require "json" # ⚠️ `on_data` 를 쓰면 json 미들웨어가 돌지 않아 여기서 직접 파싱한다
require "jwt" # 원소 하나를 키로 읽을 수 있는가 — 판정은 검증과 같은 ruby-jwt 가 한다(`readable_key?`)

module KeycloakSdk
  # DoS-safe JWKS store. Mutex cache + rate-limit + single-flight.
  # A forged signature (known kid) only gets the cache back and triggers no refetch.
  # Within the lifetime (`JWKS_MAX_AGE_SECONDS`) only an unresolved kid (force:true) triggers a refetch, and the
  # rate-limit gate stamps at the moment the refetch is decided
  # (not on success — this caps refetches even under a flood of forged kids in an IdP outage window).
  # Isomorphic with Go/Rust/Python.
  class JwksStore
    # Lifetime (seconds) of a key set obtained by a successful load — measured on the monotonic clock from when that
    # load **finished**. Once it has fully elapsed the cache is the same as cold: the next lookup fetches again with
    # the same single flight · the same failure backoff, and if that fails it ends with that error. ⚠️ It does not
    # fall back to the stale set — not even during an IdP outage (the SDK cannot tell an unreachable JWKS from
    # withdrawn keys). A successful forced refetch also restarts the lifetime. Common to the nine languages.
    JWKS_MAX_AGE_SECONDS = 300
    private_constant :JWKS_MAX_AGE_SECONDS

    # ⚠️ **Backoff for a failed fetch — a different axis from `min_refetch`.**
    # `min_refetch` (30 seconds) holds back a flood of unresolved kids *once the cache is filled*. The two below
    # hold back **the case where the cache is empty and the fetch keeps failing**. There was no gate there, so
    # as measured, 20 validations sent 20 IdP requests straight through (2026-09-04 · the same in 7 languages).
    #
    # ⚠️ **Do not reuse `min_refetch` (30 seconds) here** — a single transient 503 would become "no token can be
    # validated for 30 seconds". So it starts short, grows exponentially and has a cap.
    #
    # ⚠️ **No sleep.** A library must not hold on to the caller's thread, so inside the backoff window it **fails
    # immediately without hitting the IdP** (negative cache). The retry policy is up to the consumer.
    FAILURE_BACKOFF_BASE = 0.2 # seconds — wait after the first failure
    FAILURE_BACKOFF_CAP  = 5.0 # 초 — 지수 증가의 상한

    # ⚠️ **The cap applies before the body is read whole.** It used to take `resp.body` (the value the json
    # middleware had already parsed) as is and received as much as the server sent — a single compromised IdP could
    # have killed the validation path through memory. 51200 is Nimbus's `RemoteJWKSet.DEFAULT_HTTP_SIZE_LIMIT`, and
    # go (`jwksMaxBytes`) · rust (`JWKS_MAX_BYTES`) · java · kotlin use the same number.
    # ⚠️ Judging by `Content-Length` alone misses a response whose header is absent or false — the read is cut off
    # the moment the running total passes the cap while chunks arrive (raising inside `on_data` makes the adapter
    # abort).
    JWKS_MAX_BYTES = 51_200

    # 도는 적재 하나 — 붙은 호출들이 그 결과(집합 Hash 또는 예외)를 기다린다. 결과 없이 끝나면(적재하던 스레드가
    # kill 됐다) ABANDONED 이고, 기다리던 호출은 처음부터 다시 한다(`ClientCredentialsTokenProvider` 의 부여와 같은 꼴).
    # `forced` — 게이트를 찍고 연 강제 재조회인가(콜드·만료 적재는 아니다).
    class Flight
      ABANDONED = Object.new.freeze

      attr_reader :forced

      def initialize(forced:)
        @forced = forced
        @lock = Mutex.new
        @done = ConditionVariable.new
        @settled = false
      end

      def settle(outcome)
        @lock.synchronize do
          @outcome = outcome
          @settled = true
          @done.broadcast
        end
      end

      def wait
        @lock.synchronize do
          @done.wait(@lock) until @settled
          @outcome
        end
      end
    end
    private_constant :Flight

    # ⚠️ Do not write the default here as a number — `Config` is its single definition site. This class is an
    # ordinary public class, so a consumer can construct it directly without going through the facade, and that path
    # used to get 10 seconds instead of the documented 30 and hit the IdP 3 times as often (2026-08-13 Task D1).
    def initialize(jwks_url:, http:, min_refetch: Config::DEFAULT_JWKS_MIN_REFETCH)
      @jwks_url = jwks_url
      @http = http
      @min_refetch = min_refetch
      @mutex = Mutex.new
      @cache = nil        # {"keys" => [...]}
      @last_refetch = nil # monotonic seconds
      @fetched_at = nil   # monotonic seconds — when the load that brought in @cache finished (the lifetime's origin)
      @last_failure = nil # monotonic seconds — time of the last fetch failure
      @failures = 0       # consecutive failure count (reset to 0 on success)
      # Length (seconds) of the window the last failure opened. jitter is drawn once, when that failure is recorded,
      # and fixed here.
      @backoff_window = 0.0
      @flight = nil # the in-flight fetch (Flight), if any — at most one
    end

    # Called by the ruby-jwt jwks: loader. force=true requests a refetch for an unresolved kid.
    # ⚠️ `@mutex` guards state only — the HTTP fetch runs outside it, one at a time (single flight). A `force: false`
    # caller with a live set never waits for an in-flight fetch, so while a forced refetch is in flight a token whose
    # kid is in the still-live set validates against it. A `force: true` caller joins an in-flight fetch whether or not
    # the 30-second gate is open, except that with the gate open it only waits out a non-forced (cold or expiry) load —
    # that set may predate a rotation — and then decides again; with the gate closed and nothing in flight it gets the
    # cache (possibly nil).
    # ⚠️ Once opened, a fetch is always settled and cleared: the decision and the lead run with asynchronous
    # exceptions (Thread#kill · Thread#raise — Timeout.timeout, Rack::Timeout) deferred, admitted only around the HTTP
    # fetch, and delivered once the flight is settled. Otherwise every joiner and later caller waits forever.
    def key_set(force: false)
      loop do
        step, value = Thread.handle_interrupt(Object => :never) do
          step, value = cached_or_flight(force)
          step == :lead ? [:done, lead(value)] : [step, value]
        end
        return value if step == :done

        outcome = value.wait
        next if step == :await || outcome.equal?(Flight::ABANDONED)
        raise rethrown(outcome), cause: outcome.cause if outcome.is_a?(Exception)

        return outcome
      end
    end

    private

    # 잠금 안에서 넷 중 하나를 고른다 — [:done, 캐시(집합 또는 nil)], [:join, 도는 적재 — 그 결과를 받는다],
    # [:await, 도는 적재 — 끝나기만 기다리고 다시 판정한다], [:lead, 새 적재]. 게이트 · 백오프 판정과 게이트 도장은 이 결정
    # 자리에서만 한다.
    def cached_or_flight(force)
      @mutex.synchronize do
        cache = live_cache # nil for a set past its lifetime — everything below flows exactly as with a cold cache
        next [:done, cache] if answered_by_cache?(cache, force)
        next [takes_flight_result?(force) ? :join : :await, @flight] if @flight

        open_flight(force)
      end
    end

    # 게이트가 열린 강제 호출은 강제가 아닌 적재(도장 없음 — 회전 전 집합일 수 있다)의 결과를 받지 않는다.
    # 게이트가 닫힌 강제 호출은 무엇이 돌든 그 결과를 받는다. ⚠️ ABANDONED 된 강제 재조회에 붙었던 호출은 다시 판정해
    # 옛 집합을 받는다 — 도장은 되돌리지 않는다(origin 과 같은 동작).
    def takes_flight_result?(force)
      !force || @flight.forced || !refetch_allowed?
    end

    # 게이트가 닫힌 강제 호출은 도는 적재가 있으면 그것에 붙고(회전 직후 새 kid 의 정상 토큰들이 새 집합을 받는다), 없을
    # 때만 캐시(nil 일 수 있다)를 받는다 — nil 캐시에도 게이트가 먼저다.
    def answered_by_cache?(cache, force)
      return !cache.nil? unless force

      !refetch_allowed? && @flight.nil?
    end

    def open_flight(force)
      # ⚠️ The backoff check comes **right before** opening a fetch and **after** the 30-second gate. On a cold cache
      # the cache answers nobody, so without this line every validation goes out to the IdP (that was the original
      # defect).
      if backing_off?
        raise TransportError,
              "JWKS fetch backing off after #{@failures} consecutive failures " \
              "(retry in #{backoff_remaining.round(2)}s)"
      end

      @last_refetch = monotonic if force # stamp at decision time (a cold load spends no budget), never rolled back
      [:lead, @flight = Flight.new(forced: force)]
    end

    # 적재를 잠금 밖에서 이끈다 — 결과를 잠금 안에서 상태에 적고 그 적재를 내린 뒤 붙은 호출들에게 넘긴다. 결과 없이
    # 끝나면(Thread#kill 같은 StandardError 밖) 실패로 세지 않고 ABANDONED 를 넘긴다 — 붙은 호출은 처음부터 다시 한다.
    # ⚠️ 비동기 예외는 HTTP 동안에만 받는다(호출자는 `:never` 안에서 부른다) — ensure 의 정산은 끊기지 않는다. `fetch` 는
    # 제 실패를 전부 SDK 오류로 바꾸므로 그 밖의 예외는 바깥에서 온 것이다 — 실패로 세지 않고 ABANDONED 다.
    def lead(flight)
      outcome = Flight::ABANDONED
      outcome = Thread.handle_interrupt(Object => :immediate) do
        Thread.pass if Thread.pending_interrupt? # 미뤄 둔 예외는 여기서 — `fetch` 의 rescue 가 SDK 오류로 바꾸기 전에
        fetch
      end
    rescue Error => e
      outcome = e
      raise
    ensure
      @mutex.synchronize do
        record(outcome)
        @flight = nil
      end
      flight.settle(outcome)
    end

    def record(outcome)
      if outcome.is_a?(Exception)
        @failures += 1
        @last_failure = monotonic
        @backoff_window = backoff_delay
      elsif !outcome.equal?(Flight::ABANDONED)
        @cache = outcome
        @fetched_at = monotonic # 수명은 적재가 끝난 이 시각부터다
        @failures = 0
        @last_failure = nil
      end
    end

    # 붙은 호출이 받는 오류 — 이끈 호출의 것과 같은 클래스 · 메시지이되 그 호출의 자리에서 난 사본이다(한 예외 객체를
    # 여러 스레드가 올리지 않는다).
    def rethrown(error) = error.dup.tap { |copy| copy.set_backtrace(caller) }

    # 수명 안의 집합, 아니면 nil. 수명 판정은 이 한 자리다.
    def live_cache
      @cache if @cache && (monotonic - @fetched_at) < JWKS_MAX_AGE_SECONDS
    end

    def refetch_allowed?
      @last_refetch.nil? || (monotonic - @last_refetch) >= @min_refetch
    end

    def backing_off? = backoff_remaining.positive?

    def backoff_remaining
      return 0.0 if @last_failure.nil?

      @backoff_window - (monotonic - @last_failure)
    end

    # 지수 백오프 + jitter. jitter 는 [0.5, 1.0) 배수 — 여러 인스턴스가 같은 순간에 복구를
    # 시도해 IdP 를 다시 무너뜨리는 것(thundering herd)을 흩는다. ⚠️ 실패를 기록할 때 한 번만 부른다 — 검사마다 부르면
    # 같은 실패가 같은 순간에 한 번은 거부하고 한 번은 IdP 로 내보낸다(창이 0.5× 쪽으로 줄어 장애 중 요청이 최대 두 배).
    #
    # ⚠️ **PRNG API 를 쓰지 않고 나노초 시계에서 뽑는다.** 이 값은 비밀이 아니지만, 보안 민감
    # 코드에서 약한 PRNG 를 호출하면 정적분석이 정당하게 막는다(실측: sonar S2245 · gosec G404).
    # 일곱 언어가 **같은 관용**을 쓴다 — 하나만 `rand` 로 남으면 그 자체가 드리프트다.
    def backoff_delay
      raw = FAILURE_BACKOFF_BASE * (2**([@failures, 1].max - 1))
      [raw, FAILURE_BACKOFF_CAP].min * jitter
    end

    def jitter
      0.5 + ((Process.clock_gettime(Process::CLOCK_MONOTONIC, :nanosecond) % 1_000_000) / 2_000_000.0)
    end

    def fetch
      # ⚠️ 상한은 **상태와 무관하게** 건다. 200 만 겨누면 오류 응답의 거대 본문이 그대로
      # 들어온다 — php 가 정확히 그 순서였다(상태 검사 전에 `json_decode`). 기제는 토큰 레인과 같은 `Http.read_capped`.
      resp = Http.read_capped(@http, :get, @jwks_url, max_bytes: JWKS_MAX_BYTES, what: "JWKS")
      raise TransportError, "JWKS fetch failed: HTTP #{resp.status}" unless resp.success?

      # ⚠️ `on_data` 를 쓰면 Faraday 는 본문을 누적하지 않으므로 json 미들웨어가 돌지 않는다 —
      # 파싱은 여기서 한다. 파싱 실패도 경계에서 SDK 타입이 되어야 한다(§4).
      # ⚠️ 잘못된 UTF-8 로 풀리는 본문도 해석 실패다(`Http.utf8?`) — n·e 가 그러면 ruby-jwt 의 base64 가 검증 중에
      # raw ArgumentError 를 냈다(실측, 잠긴 json 3.0.2 에서도).
      body = begin
        parsed = JSON.parse(resp.body)
        raise JSON::ParserError, "JSON text decodes to invalid UTF-8" unless Http.utf8?(parsed)

        parsed
      rescue JSON::ParserError => e
        raise TransportError, "JWKS response unparsable (JSON::ParserError)", cause: RedactedCause.new(e)
      end
      validate_key_set!(body)
    rescue Error
      raise
    rescue StandardError => e # Faraday 밖 예외도 — net-http 0.10 의 응답 헤더 검증은 ArgumentError 다(어댑터 목록 밖)
      raise TransportError, "JWKS transport error: #{RedactedCause.describe(e)}", cause: RedactedCause.new(e)
    end

    # 파싱된 본문이 **캐시에 올려도 되는 집합인가**. 통과하면 그 본문을 돌려준다.
    #
    # ⚠️ **빈 집합은 정상 답이 아니고, 설치하면 검증기가 눈이 먼다**(go/jwt.go 와 동형 — 그쪽
    # #380 픽스의 나머지 절반이다). `[]` 는 Array 라 malformed 검사를 그대로 통과한다.
    # 200 + `{"keys":[]}` 를 주는 것은 키를 전부 회수한 IdP 가 아니라 프록시·WAF·반쯤 뜬
    # realm 이고, 좋은 캐시를 그것으로 덮으면 방금 검증되던 토큰이 거부되며 refetch 게이트가
    # 복구까지 막는다. 그래서 쓰기 **전에** 거부한다.
    #
    # ⚠️ **못 읽는 원소는 여기서 걸러 낸다**(RFC 7517 §5 — 이해 못 하는 원소는 무시한다). ruby-jwt 의 `JWT::JWK::Set` 은
    # 모르는 kty 만 건너뛰고, `n` 이 빠진 RSA · kty 없는 원소 · 숫자/null/배열 원소 하나로 키셋 전체를 `JWT::JWKError` 로
    # 거부해 같은 키셋의 정상 키로 서명한 토큰까지 거부됐다. 걸러서 남는 것이 없으면 빈 집합과 같다. ⚠️ 판정은 우리가
    # `kty`·`n`·`e` 를 보는 스키마 검사가 아니다 — 검증과 같은 ruby-jwt 에 원소마다 묻는다.
    def validate_key_set!(body)
      raise TransportError, "JWKS response malformed" unless body.is_a?(Hash) && body["keys"].is_a?(Array)

      keys = body["keys"]
      raise TransportError, "JWKS response contains no keys" if keys.empty?

      usable = keys.select { |key| usable_key?(key) }
      raise TransportError, "JWKS response contains no usable keys (#{keys.size} skipped)" if usable.empty?

      usable.size == keys.size ? body : body.merge("keys" => usable)
    end

    # 원소 하나 — ruby-jwt 가 키로 읽는가. ⚠️ 해시가 아닌 원소는 묻지 않고 버린다 — ruby-jwt 는 문자열을 **그 값이 비밀인
    # HMAC 키**로 만든다(`JWT::JWK::HMAC` 의 KTYS 에 String). JWK 는 JSON 객체다.
    # ⚠️ **대칭(oct) 키는 읽혀도 버린다** — JWKS 는 공개 문서라 그 비밀은 비밀이 아니고, HS 를 허용한 소비자에게 그 키로
    # 서명한 위조 토큰이 통과했다(실측). Keycloak 은 oct 를 내지 않는다.
    # ⚠️ **키 재료까지 읽는다**(`verify_key`). kid 가 있으면 ruby-jwt 는 n·e·x·y 를 검증 때까지 미뤄, 같은 kid 의 기형 키가
    # 앞에 오면 검증이 날것의 `NoMethodError`·`OpenSSL::PKey::EC::Point::Error` 로 샜다(§4). ⚠️ `StandardError` 를 다 잡는다 —
    # 그 둘은 `JWT::JWKError` 가 아니다.
    def usable_key?(key)
      return false unless key.is_a?(Hash)

      jwk = JWT::JWK.new(key)
      return false if jwk.is_a?(JWT::JWK::HMAC)

      jwk.verify_key
      true
    rescue StandardError
      false
    end

    def monotonic = Process.clock_gettime(Process::CLOCK_MONOTONIC)
  end
end
