# frozen_string_literal: true

module KeycloakSdk
  # Duck interface: an implementation responds to #access_token → String.
  # admin receives tokens only through this interface (no dependency on auth, §4 coupling rule).
  # Optional: #invalidate(token). When a facade admin request (not `raw`) gets HTTP 401, admin calls it with the exact
  # bearer it sent (trimmed, below) — if the provider responds to it — and still raises that request's 401 error,
  # without resending. Use it to drop a cached token the server no longer accepts.
  # admin strips leading and trailing SP · HTAB · CR · LF from that value before sending it, and if what is left is not
  # an RFC 6750 bearer token it rejects it before the request (`BearerGrammar`).
  module TokenProvider
  end

  # bearer 토큰 문법 — 아홉 SDK 가 같다(등록부 bearer-token-grammar-divergent). 앞뒤의 SP·HTAB·CR·LF 만 다듬고(NBSP·U+3000·
  # VT·FF 는 다듬지 않는다 — 그래서 NUL·VT·FF 까지 지우는 `strip` 이 아니다) 남은 것이 비지 않은 RFC 6750 b64token 이면 그 값,
  # 아니면 nil 이다. 보내는 자리(`Admin::BearerAuth`)와 캐시하는 자리(`ClientCredentialsTokenProvider`)가 이것 하나를 쓴다.
  # 다듬기와 판정을 `\A`…`\z` 매치 하나로 한다 — b64token 안에는 다듬을 글자가 없으니 「다듬고 나서 맞춘다」와 같은 뜻이다.
  # ⚠️ `\z` 다(`$` 는 줄 끝이라 "abc\nX" 를 받는다). `ascii_only?` 가 ASCII 밖·잘못된 UTF-8·ASCII 와 호환되지 않는
  # 인코딩(UTF-16 등)을 매치 전에 거른다 — 거르지 않으면 매치가 ArgumentError·Encoding::CompatibilityError 를 낸다(실측).
  module BearerGrammar
    TOKEN = %r{\A[ \t\r\n]*([A-Za-z0-9\-._~+/]+=*)[ \t\r\n]*\z}

    module_function

    def sendable(text)
      TOKEN.match(text)&.[](1) if text.ascii_only?
    end
  end
  private_constant :BearerGrammar

  # Issues a token with the client-credentials grant and caches it until it expires. Callers that arrive while a grant
  # is in flight join it and get its outcome — the same token, or an error of the same class and message; one that
  # arrives after it finished starts a new grant when the cache is still empty or expired (no failure is cached).
  # The caching provider the admin facade consumes (never inject the uncached AuthClient directly — §4 cache
  # invariant).
  class ClientCredentialsTokenProvider
    include TokenProvider

    # 도는 부여 하나 — 붙은 호출들이 그 결과(토큰 String 또는 예외)를 기다린다. 결과 없이 끝나면(부여하던 스레드가
    # kill 됐다) ABANDONED 이고, 기다리던 호출은 처음부터 다시 한다.
    class Flight
      ABANDONED = Object.new.freeze

      def initialize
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

    def initialize(config:, http:)
      @config = config
      @http = http
      @token_url = OidcEndpoints.from_config(config).token
      @mutex = Mutex.new
      @cached = nil
      @deadline = 0.0 # monotonic seconds (`monotonic`) — the cache serves @cached while monotonic < @deadline
      @flight = nil
    end

    # ⚠️ The default `inspect` prints every instance variable, and this class holds the **raw access token string**
    # in `@cached` (`ts.access_token` — not a TokenSet, so `TokenSet#inspect` does not kick in).
    # Measured (2026-09-12): before the override, `p provider` printed `@cached="AT-CENSUS-TOKEN-…"` verbatim.
    # It was a **mismatch between siblings**: `Config` · `TokenSet` have an override and only this type lacked one.
    # ⚠️ Whether a token is cached stays visible — printing `***` for an empty cache would be a false signal that
    # "there is a token".
    def inspect
      "#<KeycloakSdk::ClientCredentialsTokenProvider config=#{@config.inspect} " \
        "cached=#{@cached ? '"***"' : 'nil'} deadline=#{@deadline.inspect}>"
    end
    alias to_s inspect

    def access_token
      loop do
        flight, leading = cached_or_flight
        return flight if flight.is_a?(String)
        return lead(flight) { grant } if leading

        outcome = flight.wait
        next if outcome.equal?(Flight::ABANDONED)
        raise rethrown(outcome), cause: outcome.cause if outcome.is_a?(Exception)

        return outcome
      end
    end

    # Drops the cached token if it is `token` — the admin facade calls this with the bearer it sent when that request
    # got HTTP 401, so the next call grants again. A token granted since (not equal to `token`) is kept. Returns nil.
    def invalidate(token)
      @mutex.synchronize do
        if @cached && @cached == token
          @cached = nil
          @deadline = 0.0
        end
      end
      nil
    end

    private

    # 잠금 안에서 셋 중 하나를 고른다 — 신선한 캐시(토큰 String), 도는 부여에 붙기([flight, false]), 새 부여를
    # 이끌기([flight, true]). 부여 자체(I/O)는 잠금 밖이다 — 쥔 채 받으면 실패한 부여 뒤 기다리던 호출이 저마다 다시 받는다.
    def cached_or_flight
      @mutex.synchronize do
        return @cached if @cached && monotonic < @deadline
        return [@flight, false] if @flight

        @flight = Flight.new
        [@flight, true]
      end
    end

    # 부여(블록 — `grant`)를 이끈다 — 성공이면 캐시를 채우고, 어느 쪽이든 그 부여를 내리고(뒤에 온 호출은 새 부여를 한다)
    # 결과를 붙은 호출들에게 넘긴다. 결과 없이 끝나면(Thread#kill 같은 StandardError 밖) ABANDONED 를 넘긴다.
    def lead(flight)
      outcome = Flight::ABANDONED
      granted = yield
      outcome = granted.first
    rescue StandardError => e
      outcome = e
      raise
    ensure
      @mutex.synchronize do
        @cached, @deadline = granted if granted
        @flight = nil
      end
      flight.settle(outcome)
    end

    # 붙은 호출이 받는 오류 — 이끈 호출의 것과 같은 클래스 · 메시지(· oauth_error 같은 속성)이되 그 호출의 자리에서 난
    # 사본이다(한 예외 객체를 여러 스레드가 올리지 않는다).
    def rethrown(error)
      copy = error.dup
      copy.set_backtrace(caller)
      copy
    end

    # Checked before caching — a token that every admin request would reject is not held until it expires (the next
    # call asks the IdP again). Unknown expiry (no `expires_in`) counts as expired — the next call asks again, as
    # `TokenSet#expired?` says. A guessed lifetime (this was `now + 60`) serves a token the IdP may have retired.
    # The deadline is on the monotonic clock (registry token-cache-wall-clock): with `TokenSet#expires_at` (the wall
    # clock), a wall clock step back after the grant kept serving a token past its lifetime, and one forward granted
    # again early. `TokenSet#expires_at` itself stays on the wall clock.
    def grant
      ts = request_token
      token = BearerGrammar.sendable(ts.access_token)
      unless token
        raise AuthError, "token response has no usable access_token: it is not an RFC 6750 bearer token (b64token)"
      end

      now = monotonic
      [token, ts.expires_in&.positive? ? now + ts.expires_in - cache_lead(ts.expires_in) : now]
    end

    def monotonic = Process.clock_gettime(Process::CLOCK_MONOTONIC)

    # How long before its expiry a token stops being served from the cache: the clock skew when `expires_in` is longer
    # than it, else floor(expires_in / 2). With the skew as every token's lead, one that lived no longer than the skew
    # was never cached and every admin call made a grant (registry token-cache-margin-is-clock-skew). Asked only for a
    # positive `expires_in` — a token with none, or 0 or less, is not cached (`grant`).
    def cache_lead(expires_in)
      skew = @config.clock_skew
      expires_in <= skew ? expires_in / 2 : skew
    end

    # 본문은 `Http::TOKEN_RESPONSE_MAX_BYTES` 까지만 읽는다 — 넘으면 `TransportError` 이고 admin 요청은 나가지 않는다.
    # 끝까지 왔지만 못 읽는 응답은 `AuthError` 다(`TokenResponse` — 200 은 거기서, 그 밖의 상태는 아래 상태 검사가) — admin
    # 의 자기 그랜트가 auth 레인과 같은 계급을 받는 자리다(D4). 성공은 200 하나다 — 그 밖의 2xx 도 오류 상태다(등록부
    # token-success-status-range-divergent · 예전에는 `success?`, 어느 2xx 든). 200 이라도 OAuth `error` 를 실은 본문은 오류
    # 상태와 같은 실패이고, 어느 쪽이든 그 토큰은 캐시하지도 admin 요청에 싣지도 않는다(등록부 auth-2xx-error-code-divergent).
    # 요청과 token_type 판정은 `AuthClient#client_credentials_token` 과 같다(등록부 client-credentials-implemented-twice —
    # `client_credentials_parity_spec.rb`): 클라이언트 인증은 `TokenResponse.client_auth`(시크릿이 있으면 HTTP Basic — 본문에
    # id·secret 을 싣지 않는다, 없으면 본문의 `client_id` 만), 빈 scope 는 보내지 않고(`TokenResponse.sendable_form`),
    # token_type 이 bearer(대소문자 무시)가 아닌 객체 응답은 auth 와 같은 문구의 AuthError 다(토큰을 캐시하지 않는다).
    # 예전에는 id·secret 을 본문에 싣고 `scope=` 를 보냈고 token_type 을 보지 않았다.
    def request_token
      headers, client = TokenResponse.client_auth(@config)
      form = TokenResponse.sendable_form({ grant_type: "client_credentials", scope: @config.scopes.join(" "),
                                           **client })
      resp = TokenResponse.decode_token(Http.read_capped(@http, :post, @token_url,
                                                         body: form, headers: headers,
                                                         max_bytes: Http::TOKEN_RESPONSE_MAX_BYTES, what: "token"))
      refuse(resp) unless resp.status == 200 && !TokenResponse.names_error?(resp.body)
      require_bearer!(resp.body)

      TokenSet.from_response(resp.body, received_at: Time.now.to_f)
    rescue Error
      raise
    rescue StandardError => e # Faraday 밖 예외도 — net-http 0.10 의 응답 헤더 검증은 ArgumentError 다(어댑터 목록 밖)
      raise TransportError, "token endpoint transport error: #{RedactedCause.describe(e)}", cause: RedactedCause.new(e)
    end

    # 객체 응답의 token_type 이 bearer(ASCII 대소문자 무시)가 아니면 — 없거나 문자열이 아니어도 — AuthError 다. 조건은 auth 의
    # 그랜트 판정(`AuthClient#oauth_token` 의 `token_type&.downcase == "bearer"`)이고 문구는 auth 가 같은 응답에 내는 그것이다
    # (`auth_client_spec.rb` 의 token_type 칸). 코드는 싣지 않는다. 객체가 아닌 본문은 전처럼 `TokenSet.from_response` 가 본다.
    def require_bearer!(body)
      return unless body.is_a?(Hash)

      token_type = body["token_type"]
      return if token_type.is_a?(String) && token_type.downcase == "bearer"

      raise AuthError, "client-credentials failed: unusable token response (RuntimeError)"
    end

    # 200 이 아니거나 OAuth `error` 를 이름한(`TokenResponse.names_error?` — 문자열이 아니어도) 토큰 응답의 거부 — 코드는
    # 문자열이고 보낸 시크릿과 겹치지 않을 때만 싣는다(등록부 token-response-residual-divergence A).
    def refuse(resp)
      code = OAuthErrorCode.carried(TokenResponse.oauth_error(resp.body), [@config.client_secret])
      raise AuthError.new("client-credentials token request failed: HTTP #{resp.status}", oauth_error: code)
    end
  end
end
