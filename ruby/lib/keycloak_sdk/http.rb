# frozen_string_literal: true

require "base64"
require "faraday"
require "faraday/net_http"
require "json"
require "uri"

module KeycloakSdk
  # The Content-Type lines of a response as they came off the socket — the fiber-local `Http.read_capped` arms for the
  # framing hook (`BoundedReads#kcsdk_note_head`) and the response env member it hands to `TokenResponse.decode_token`.
  # ⚠️ Not public API — both sides are internal (`private_constant` below).
  CONTENT_TYPE_LINES = :kcsdk_content_type_lines
  private_constant :CONTENT_TYPE_LINES

  # Shared Faraday connection factory. It injects the timeouts from config and
  # never installs the follow_redirects middleware (SSRF hardening — Faraday does not follow by default).
  # The capped body read (`read_capped`) lives here too — the token · introspection · logout · JWKS lanes use the same
  # mechanism.
  module Http
    # ⚠️ **응답 **틀**(상태 줄·헤더 줄·청크 크기/확장 줄·트레일러)의 상한.** `read_capped` 의 1 MiB 는 `on_data` 로 오는
    # **본문 바이트**만 본다 — net-http(net-protocol 의 `BufferedIO`)는 그 앞뒤로 틀을 한도 없이 읽는다(헤더·트레일러는
    # `readuntil("\n")`, 청크 크기/확장 줄도 `readline`). 그래서 16 MiB 헤더 한 줄·청크 확장·트레일러가 상한 밖이었다
    # (response-framing-unbounded · 2026-10-09 실측 · auth·admin 같다). 다른 여덟 언어는 전부 틀을 묶는다(.NET 64 KiB ·
    # Go 64 KiB · Java 8,192/100 · undici · h11 · hyper).
    #
    # ⚠️ **두 상한은 함께 움직인다.** `MAX_FRAMING_LINE_BYTES` 는 한 **줄**(F1·F2·F3b — 거대한 줄 하나)을, `MAX_FRAMING_BYTES`
    # 는 한 **응답의 틀 전체**(F3a — 작은 줄 다수)를 묶는다. 둘 중 하나만 두면 다른 공격이 지나간다(변이 증명 M1·M2).
    # ⚠️ **틀 예산은 본문 중에 읽히는 청크 크기 줄도 센다** — 그래서 큰 본문을 수십 바이트 청크로 잘게 쪼갠 응답은
    # 거부된다. Keycloak·주류 리버스 프록시는 KiB 단위로 청크하므로(nginx proxy_buffer 4–8 KiB) 현실 트래픽은 통과한다
    # (control: `response_framing_cap_spec` 의 「realistically chunked multi-chunk body」). admin 레인은 본문 상한이 없어
    # 이 예산이 **순수 안전 추가**다(잘게 쪼갠 무한 청크 틀을 여기서 끊는다).
    #   · 8,192 = Java MessageConstraints 줄 한도. Keycloak 26.6 의 가장 긴 응답 틀 줄 85 B(Go 실측)의 ×96.
    #   · 65,536 = .NET 헤더+트레일러 한도 · Go 머리 블록 한도. Keycloak 머리 블록 ≤339 B · 브라우저 로그인 최대 3,018 B
    #     (둘 다 Go 실측) — SDK 가 받는 것의 ×19 이상이라 기본 서버가 어떤 프록시를 거쳐 보내도 거부하지 않는다.
    # ⚠️ 맨 십진 리터럴 — 교차언어 가드가 이 줄을 읽을 수 있어야 한다(`TOKEN_RESPONSE_MAX_BYTES` 와 같은 관용).
    MAX_FRAMING_LINE_BYTES = 8_192
    MAX_FRAMING_BYTES = 65_536
    # ⚠️ 메시지에 바이트를 싣지 않는다(상수 문자열) — 다른 경계와 같은 규율(§4 · `RedactedCause`).
    FRAMING_LINE_MSG = "HTTP response framing line exceeds #{MAX_FRAMING_LINE_BYTES} bytes".freeze
    FRAMING_TOTAL_MSG = "HTTP response framing exceeds #{MAX_FRAMING_BYTES} bytes".freeze
    # ⚠️ 공개 API 가 아니다 — 교차언어 내부 값이다(Go 의 responseHeaderMaxBytes 도 비노출). 시험은 const_get 으로 본다.
    private_constant :MAX_FRAMING_LINE_BYTES, :MAX_FRAMING_BYTES, :FRAMING_LINE_MSG, :FRAMING_TOTAL_MSG
    # Byte cap on the response bodies of the token endpoint (three grants · the admin lane's own token), introspection
    # and logout. 1 MiB is 16 times the longest Bearer that Keycloak 26.6 accepts with its default settings
    # (65,459 bytes — one more and it is HTTP 431), so no token the server accepts is refused, and an endless body
    # stops here.
    # ⚠️ Do not borrow the JWKS's 51,200 — a service-account token grows with the number of realms it manages.
    # ⚠️ It must be a bare decimal literal — the nine SDKs use the same value and a cross-language guard reads this
    # line.
    TOKEN_RESPONSE_MAX_BYTES = 1_048_576

    # ⚠️ **SDK 가 직접 읽는 요청은 인코딩 없는 본문을 청한다.** Accept-Encoding 이 없으면 net-http 가 gzip 을 청하고
    # 스스로 푸는데, 그 inflater 는 상한에서 읽기를 끊어도 ensure 에서 `Inflater#finish` 로 **지금 읽은 압축 조각을
    # 끝까지** 푼다 — 16 KiB 조각 하나가 공백이면 ~16 MiB 다(실측: JWKS 상한이 지켜진 채 피크 +24 MB).
    # 요청에 이 헤더가 있으면 net-http 는 자기 것을 붙이지 않고 풀지도 않는다. 그래도 gzip 을 보내는 서버는
    # 압축된 바이트가 그대로 와 JSON 으로 읽히지 않으므로 SDK 오류로 닫힌다.
    IDENTITY = { "Accept-Encoding" => "identity" }.freeze

    # admin 응답의 본문을 얼마나 읽는가(admin-response-body-unbounded) — admin 커넥션의 `Admin::SettleBody` 가 요청 하나의
    # 전송 동안만 거는 파이버 지역 값이다. 300 이상의 본문은 `TOKEN_RESPONSE_MAX_BYTES` 에서 자르고, 파사드
    # 쓰기(요청 옵션의 표시)의 2xx 본문은 읽지 않는다 — 둘 다 net-http 가 머리를 읽은 뒤·본문을 읽기 전에 정한다
    # (`BoundedTransport#request`). 그 밖의 성공 본문은 지금처럼 끝까지 읽는다.
    SETTLE = :kcsdk_admin_settle

    # Faraday 의 JSON 응답 규칙 그대로(JSON 콘텐츠 타입만 · 빈 본문은 nil · 해석 실패는 Faraday::ParsingError).
    # 스트리밍으로 읽은 본문은 커넥션의 json 미들웨어가 보지 못하므로(그때 본문은 비어 있다) 여기서 같은 규칙을 건다.
    JSON_RESPONSE = Faraday::Response::Json.new(nil, content_type: /\bjson$/)
    # 같은 규칙이되 Content-Type 을 보지 않는다(빈 목록 — 미들웨어의 `@content_types.empty?`) — 토큰 엔드포인트의 응답
    # (`TokenResponse.decode_token`)은 헤더가 무엇이든 본문이 판정한다.
    # ⚠️ `allow_duplicate_key: true` — 반복된 멤버 이름은 파서가 아니라 `TokenResponse.repeated_member_name?` 가 가른다.
    # json 3 은 그 옵션이 없으면 이름을 인용한 ParserError 를 내고(그 판정이 json 판에 달려 있었다 — `json` 은 gemspec 의존이
    # 아니고 2.x 는 마지막 값을 쓴다), 2.20–2.21 은 이름을 인용한 경고를 stderr 에 쓴다. 옵션을 주면 2.9.1 · 2.20 · 2.21 ·
    # 3.0 · 3.1 · 3.2 가 모두 조용히 마지막 값을 둔다(실측 2026-12-04) — 그 본문은 어차피 쓰지 않는다.
    ANY_JSON_RESPONSE = Faraday::Response::Json.new(nil, content_type: [],
                                                         parser_options: { allow_duplicate_key: true })
    UNDECODABLE = "JSON text decodes to invalid UTF-8"
    private_constant :IDENTITY, :SETTLE, :JSON_RESPONSE, :ANY_JSON_RESPONSE, :UNDECODABLE

    # 소켓 하나에 거는 **싱글턴 확장** — 전역 몽키패치가 아니라 이 SDK 가 연 `BufferedIO` 인스턴스 하나에만 붙는다
    # (`BoundedHttp#on_connect`). 호스트 애플리케이션의 net-http 는 건드리지 않는다.
    #
    # 틀 줄은 전부 `readuntil`/`readline` 로 읽힌다(상태 줄·헤더 줄·청크 크기/확장 줄·트레일러 — `readline` 은
    # `readuntil("\n").chop`). `readuntil` 은 net-protocol 원판과 **같은 버퍼 주사**를 하되(종단 문자를 `@rbuf` 에서 찾고,
    # 못 찾을 때만 `rbuf_fill` 로 소켓에서 16 KiB 를 더 받는다), 채우기 **전에** 두 상한을 건다: 쌓인 부분 줄이
    # `MAX_FRAMING_LINE_BYTES` 를 넘으면(F1·F2·F3b — 거대한 줄 하나) 그 자리에서, 한 응답의 틀 누적이
    # `MAX_FRAMING_BYTES` 를 넘으면(F3a — 작은 줄 다수) 거부한다. 원판이 종단 문자를 찾을 때까지 16 MiB 를 통째로
    # 담은 **뒤** 돌려주던 것을, 채우기 루프 안에서 끊는다.
    #
    # ⚠️ **net-protocol `BufferedIO` 내부(`@rbuf`·`@rbuf_offset`·private `rbuf_fill`·`rbuf_consume`)에 기댄다.**
    # 한 바이트씩 읽는 `read(1)` 은 F3a 의 64 KiB 를 쌓느라 할당을 10 MB 넘게 튀겼다(실측) — 버퍼 주사는 그 churn 이 없다.
    # 이 내부가 바뀌면 조용히 깨지므로 `http_framing_pins_spec` 이 그 모양(ivar·메서드·`readuntil`/`readline` 호출 경로)을
    # 핀으로 고정해 **시끄럽게** 실패시킨다. 그 내부는 net-protocol 0.2.1(루비 3.2 하한)·0.2.2·0.3.0·0.4.0 에서 같고,
    # 0.3.0 이 `readuntil` 에 `limit:` 키워드를 더했다 — net-http 0.10 은 모든 틀 줄을 그것으로 읽는다(아래).
    # ⚠️ 거부는 `TransportError`(상수 메시지) — net-http 가 인식하지 않는 타입이라 그 **바깥** rescue 가 소켓을 닫고
    # 다시 던진다(비우지 않는다 · idempotent 재시도 목록에 없어 재시도도 안 된다). Faraday 어댑터의
    # `NET_HTTP_EXCEPTIONS` 에도 없어 공개 경계까지 `TransportError` 로 그대로 올라간다.
    module BoundedReads
      # 1xx 의 상태 줄 — net-http 가 다음 응답을 기다리는 중간 응답(`HTTPInformation`). 모양은 net-http 의 상태 줄 정규식과 같다.
      INTERIM_STATUS = %r{\AHTTP(?:/\d+\.\d+)?\s+1\d\d(?:\s|\z)}in

      # 블록 동안 이 파이버의 SDK 소켓이 응답 머리의 Content-Type 줄을 `head` 에 적는다(`kcsdk_note_head` — `Http.read_capped`).
      def self.noting_head(head)
        previous = Thread.current[CONTENT_TYPE_LINES]
        Thread.current[CONTENT_TYPE_LINES] = head
        yield
      ensure
        Thread.current[CONTENT_TYPE_LINES] = previous
      end

      def kcsdk_reset_framing!
        @kcsdk_framing_total = 0
      end

      # ⚠️ 시그니처는 net-protocol 원판(0.3.0+)과 같아야 한다 — net-http 0.9.x 이하는 `sock.readuntil("\n", true)` 로
      # 위치 인자로, 0.10 은 `sock.readuntil("\n", ignore_eof, limit: 1 MiB)` 로 키워드를 붙여 부른다. 키워드를 못 받으면
      # SDK 의 HTTP 호출이 전부 ArgumentError 다(net-protocol 0.4.0 실측). 그래서 `ignore_eof` 를 키워드로 바꾸지 않는다
      # (Style/OptionalBooleanParameter 를 그 이유로 끈다).
      # `limit:` 은 원판의 뜻 그대로다 — 같은 검증(ArgumentError), 넘으면 `Net::ReadLimitExceeded` 이고 소비하지 않는다
      # (net-http 0.10 이 그것을 HTTPBadResponse 로 바꾼다). SDK 의 두 상한을 먼저 본다 — 둘 다 넘으면 SDK 오류가 이긴다.
      def readuntil(terminator, ignore_eof = false, limit: nil) # rubocop:disable Style/OptionalBooleanParameter
        kcsdk_check_limit(limit)
        @kcsdk_framing_total ||= 0
        offset = @rbuf_offset
        begin
          until (idx = @rbuf.index(terminator, offset))
            kcsdk_bound_line(@rbuf.bytesize - @rbuf_offset, limit) # 이 줄에 쌓인, 아직 소비되지 않은 바이트
            # 원판(0.3.0+)과 같은 되감기 — 두 바이트 종단 문자가 읽기 경계에 걸쳐도 찾는다(0.2.x 는 놓쳤다).
            # net-http 의 `"\n"` 에서는 `@rbuf.bytesize` 와 같다.
            offset = [@rbuf.bytesize - terminator.bytesize + 1, @rbuf_offset].max
            rbuf_fill
          end
          len = idx + terminator.bytesize - @rbuf_offset
          kcsdk_bound_line(len, limit)
          line = rbuf_consume(len)
        rescue EOFError
          raise unless ignore_eof

          line = rbuf_consume
        end
        kcsdk_charge_framing(line.bytesize)
        kcsdk_note_head(line)
        line
      end

      def readline
        readuntil("\n").chop
      end

      private

      # ⚠️ **Content-Type 줄을 net-http 가 다듬기 전의 바이트로 적는다**(batch r R5 — t1 t2 · u1 u2). net-http 는 헤더 줄을
      # `line.strip.split(/\s*:\s*/, 2)` 로 읽어 값 앞뒤의 VT · FF · NUL · CR 까지 지운다 — `TokenResponse.json_type?` 가 SP ·
      # HTAB 만 다듬어도 그 앞에서 이미 사라져 `application/json` + VT 가 받아들여졌다(main aa0a5339 실측). `Http.read_capped`
      # 가 건 동안(파이버 지역 `CONTENT_TYPE_LINES` — `SETTLE` 과 같은 관용)만, **마지막(1xx 가 아닌) 응답 머리**의 Content-Type
      # 줄마다 첫 `:` 뒤의 바이트를 그대로 적는다(obs-fold 이어진 줄은 그 값에 붙인다). 머리가 끝나면 더 적지 않는다 — 청크
      # 크기 줄 · 트레일러는 머리가 아니다. 판정은 `TokenResponse.decode_token` 이 한다(JWKS · logout · admin 은 보지 않는다).
      def kcsdk_note_head(line)
        head = Thread.current[CONTENT_TYPE_LINES]
        return if head.nil? || head.key?(:lines)

        text = line.b.chomp
        if !head.key?(:final) # 상태 줄이 머리 하나를 연다
          head.merge!(final: !INTERIM_STATUS.match?(text), current: [], field: nil)
        elsif !text.empty?
          kcsdk_note_field(head, text)
        elsif head[:final] # 빈 줄이 닫는다 — 마지막 머리면 그 값들이 답이고, 1xx 면 다음 상태 줄을 기다린다
          head[:lines] = head[:current]
        else
          head.delete(:final)
        end
      end

      # 헤더 줄 하나 — net-http 와 같이 SP · HTAB 로 시작하면 앞 헤더의 이어진 줄이다(그 헤더가 Content-Type 이면 값에 붙인다).
      def kcsdk_note_field(head, text)
        if head[:field] && [0x20, 0x09].include?(text.getbyte(0))
          head[:current][-1] << text if head[:field] == :content_type
          return
        end
        name, value = text.split(":", 2)
        head[:field] = value && name.strip.downcase == "content-type" ? :content_type : :other
        head[:current] << value if head[:field] == :content_type
      end

      # ⚠️ 이름은 전부 `kcsdk_` 로 시작한다 — 싱글턴 확장은 원판의 같은 이름 메서드를 **가린다**(원판 안의 호출까지).
      # 원판이 `limit:` 검증을 들인 판이 바로 0.3.0 이라, `check_limit` 같은 맨 이름은 언젠가 원판과 겹칠 수 있다.

      # 줄 하나(`len` 바이트 — 채우는 중이면 쌓인 몫)를 소비하기 **전에** 본다: SDK 의 두 상한, 그다음 호출자의 `limit:`.
      def kcsdk_bound_line(len, limit)
        raise KeycloakSdk::TransportError, FRAMING_LINE_MSG if len > MAX_FRAMING_LINE_BYTES
        raise KeycloakSdk::TransportError, FRAMING_TOTAL_MSG if @kcsdk_framing_total + len > MAX_FRAMING_BYTES
        raise kcsdk_limit_error, "exceeded the #{limit} byte read limit" if limit && len > limit
      end

      # ⚠️ `Net::ReadLimitExceeded` 는 net-protocol 0.3.0+ 에만 있다 — `limit:` 을 넘기는 net-http 0.10 은 그 판을 요구하지만,
      # 0.2.x 에서 누가 직접 넘기면 NameError 가 났다(Grok 적대 레그). 그때는 그 부모 `Net::ProtocolError` 다 — 둘 다
      # Faraday 어댑터가 `ConnectionFailed` 로 바꾼다. 전역 상수를 세우지 않는다(싱글턴 확장 규율).
      def kcsdk_limit_error
        defined?(Net::ReadLimitExceeded) ? Net::ReadLimitExceeded : Net::ProtocolError
      end

      # 원판과 같은 검증 — `Integer ===` 는 호출자의 값에 메서드를 부르지 않는다(원판 주석과 같은 이유).
      def kcsdk_check_limit(limit)
        return if limit.nil? || (Integer === limit && limit.positive?) # rubocop:disable Style/CaseEquality

        got = Integer === limit ? limit : "a non-Integer" # rubocop:disable Style/CaseEquality
        raise ArgumentError, "limit must be a positive Integer, got #{got}"
      end

      # 돌려줄 줄 하나를 틀 예산에 올린다 — EOF 로 끝난 부분 줄(`ignore_eof`)은 `kcsdk_bound_line` 을 지나지 않으므로 여기서
      # 두 상한을 다시 본다(원판도 그 갈래에는 `limit:` 을 걸지 않는다).
      def kcsdk_charge_framing(len)
        raise KeycloakSdk::TransportError, FRAMING_LINE_MSG if len > MAX_FRAMING_LINE_BYTES

        @kcsdk_framing_total += len
        raise KeycloakSdk::TransportError, FRAMING_TOTAL_MSG if @kcsdk_framing_total > MAX_FRAMING_BYTES
      end
    end

    # ⚠️ **프록시 CONNECT 응답의 틀 상한** — HTTPS 대상을 프록시로 부르면 net-http `connect` 는 프록시 소켓 위에 **지역**
    # `BufferedIO` 를 따로 만들어 CONNECT 응답(`HTTPResponse.read_new`)을 읽는다. `on_connect` 보다 앞이라 `BoundedReads` 가
    # 그 읽기를 못 봤다(ruby-framing-proxy-connect-unbounded — net-http 0.9.1 은 996,039 B 머리 블록도 받고 TLS 로
    # 넘어갔고, 0.10.0 은 상태 줄·블록을 1 MiB 까지 받았다 · 65,536 B 넘는 헤더 값만 다 읽은 뒤 raw ArgumentError).
    # 그 `BufferedIO` 는 잡을 자리가 없으니(전역 패치 금지) 그것이 읽는 **소켓 하나**에 건다 — `rbuf_fill` 이 부르는
    # `read_nonblock` 이 돌려준 바이트를 세어 `BoundedReads` 와 같은 두 상한(줄은 종단 문자까지 8,192 · 블록은 빈 줄까지
    # 65,536)을 넘으면 같은 상수 메시지의 `TransportError` 다(`connect` 의 rescue 가 그 소켓을 닫는다). 빈 줄(첫 줄 뒤의
    # "\r\n"·"\n" — 두 읽기에 갈려도)에서 꺼진다: 그 뒤 바이트는 손대지 않고 돌려주고(net-http 가 버린다) 그 소켓의 뒤
    # 읽기는 세지 않는다.
    # ⚠️ 빈 줄은 "\r\n"·"\n" 둘뿐이다(0.10 의 `chomp` 와 같다) — 0.9.1 처럼 공백만 있는 줄까지 끝으로 보면 그 줄 하나로
    # 상한을 끌 수 있다.
    module ConnectFraming
      # 시그니처는 상류(`IO`·`OpenSSL::Buffering`)와 같다 — `BufferedIO#rbuf_fill` 은 `read_nonblock(BUFSIZE, tmp,
      # exception: false)` 로 부르고(`http_framing_pins_spec`), 받은 버퍼를 같은 객체로 돌려받기를 기대한다.
      def read_nonblock(len, buf = nil, exception: true)
        chunk = super
        kcsdk_connect_scan(chunk) if @kcsdk_connect_armed && chunk.is_a?(String)
        chunk
      end

      def kcsdk_arm_connect_framing!
        @kcsdk_connect_armed = true
        @kcsdk_connect_total = 0  # 끝난 줄들의 바이트(종단 문자 포함)
        @kcsdk_connect_line = 0   # 지금 줄에 쌓인 바이트 — 아직 "\n" 전
        @kcsdk_connect_last = nil # 그 쌓인 바이트의 마지막 — "\r" 하나로 읽기가 끝났으면 다음 읽기의 "\n" 과 빈 줄이다
      end

      def kcsdk_connect_framing_armed?
        @kcsdk_connect_armed == true
      end

      private

      # ⚠️ 바이트 위치로 읽는다(`byteindex`·`getbyte`) — 소켓이 돌려주는 BINARY 문자열에서 위치는 늘 바이트다.
      def kcsdk_connect_scan(chunk)
        from = 0
        while @kcsdk_connect_armed && (eol = chunk.byteindex("\n", from))
          kcsdk_connect_line_end(chunk, from, eol)
          from = eol + 1
        end
        kcsdk_connect_partial(chunk, from) if @kcsdk_connect_armed && from < chunk.bytesize
      end

      # 빈 줄 = 첫 줄이 아닌 "\n"(1 바이트) 또는 "\r\n"(2 바이트) — 2 바이트 줄의 "\r" 은 "\n" 바로 앞 바이트다.
      def kcsdk_connect_line_end(chunk, from, eol)
        before = eol > from ? chunk.getbyte(eol - 1) : @kcsdk_connect_last
        len = @kcsdk_connect_line + eol + 1 - from
        kcsdk_connect_bound(len)
        blank = @kcsdk_connect_total.positive? && (len == 1 || (len == 2 && before == 13))
        @kcsdk_connect_total += len
        @kcsdk_connect_line = 0
        @kcsdk_connect_armed = false if blank
      end

      def kcsdk_connect_partial(chunk, from)
        @kcsdk_connect_line += chunk.bytesize - from
        @kcsdk_connect_last = chunk.getbyte(-1)
        kcsdk_connect_bound(@kcsdk_connect_line)
      end

      # `BoundedReads#kcsdk_bound_line` 와 같은 경계다 — 줄이든 블록이든 상한과 **같으면** 받고 넘으면 거부한다.
      def kcsdk_connect_bound(len)
        raise KeycloakSdk::TransportError, FRAMING_LINE_MSG if len > MAX_FRAMING_LINE_BYTES
        raise KeycloakSdk::TransportError, FRAMING_TOTAL_MSG if @kcsdk_connect_total + len > MAX_FRAMING_BYTES
      end
    end

    # ⚠️ **응답은 요청을 보낸 때부터 읽기 타임아웃 안에 다 읽는다**(response-read-deadline-divergent). net-protocol 의 읽기
    # 타임아웃은 기다림 **하나**를 묶을 뿐이라, 바이트를 그보다 조금 짧은 간격으로 흘리는 서버 앞에서 응답 하나가 흘린 바이트
    # 마다 간격 하나씩 걸렸다(수정 전 실측 2026-10-29 · 읽기 타임아웃 1 초 · 마지막 10 바이트를 0.7 초마다: 토큰·JWKS·admin 이 7,069–7,128 ms
    # 뒤 성공 · TLS 본문 레코드의 바이트를 흘리면 22,929 ms 뒤 성공 — `response_read_deadline_spec`). `begin_transport` 가
    # 요청마다 마감을 걸고(`kcsdk_arm_deadline!`) 이 소켓의 읽기 시도마다 본다 — 넘었으면 net-protocol 이 읽기 타임아웃에 내는
    # 것과 같은 `Net::ReadTimeout` 이다(Faraday 의 TimeoutError → 경계의 TransportError · 메시지는 소켓뿐). 상태 줄·헤더·틀·
    # 본문이 다 이 읽기로 오고, 최악은 마감 + 읽기 타임아웃 하나다. 스레드·타이머를 두지 않는다.
    # ⚠️ **`rbuf_fill` 입구가 아니라 `read_nonblock` 이다** — `rbuf_fill` 은 `:wait_readable` 마다 기다렸다 다시 읽고, TLS 는
    # 레코드가 다 올 때까지 읽을 것이 없어 채우기 하나 안에서 기다림이 이어진다(입구에서만 보면 위 TLS 가 그대로다).
    # 닫힌 소켓은 보지 않는다 — 끊은 뒤의 읽기는 원판대로 IOError 다(`read_error_body` 가 그것만 삼킨다).
    module ReadDeadline
      def kcsdk_arm_deadline!(seconds)
        @kcsdk_deadline = seconds && (Process.clock_gettime(Process::CLOCK_MONOTONIC) + seconds)
      end

      # 시그니처는 상류(`IO`·`OpenSSL::Buffering`)와 같다 — `ConnectFraming` 과 같은 까닭.
      def read_nonblock(len, buf = nil, exception: true)
        raise Net::ReadTimeout, to_io if kcsdk_past_deadline?

        super
      end

      private

      def kcsdk_past_deadline?
        !@kcsdk_deadline.nil? && !closed? && Process.clock_gettime(Process::CLOCK_MONOTONIC) >= @kcsdk_deadline
      end
    end

    # `Net::HTTP` 인스턴스의 싱글턴에 **prepend** 해 소켓이 만들어지는 자리(`on_connect`, `connect` 끝)에서 그 소켓에만
    # `BoundedReads`(와 그 IO 에 `ReadDeadline`)를 건다. `begin_transport` 는 요청마다 틀 예산을 0 으로 되돌리고 읽기 마감을
    # 건다 — keep-alive 로 연결을 재사용해도 다음 응답은 새 예산·새 마감을 받는다(한 요청의 1xx 중간 응답들은 같은 예산을
    # 나눠 쓴다 — 그래야 1xx 홍수도 묶인다).
    # ⚠️ **`Net::HTTP` 를 하위 클래스로 두지 않는다.** 그 하위 클래스 인스턴스가 Faraday 스택에 남으면 공개 표면 가드의
    # 객체 걷기(`facade_dump_spec`·`hostile_path_matrix_spec`)가 그 세 시험을 끝내지 못했다(실측: 90–150 초 timeout 에
    # 죽었다 — 이 설계로 바꾼 뒤 같은 셋은 14 초). 원인은 가드 코드를 읽은 추정이다 — SDK 네임스페이스로 보고 그 상속 공개
    # 메서드(Net::HTTP 수백 개)를 불러 실 네트워크에서 기다린다. 표준 어댑터 + 인스턴스 prepend 는 그래프에 SDK 이름의
    # 어댑터·HTTP 타입을 남기지 않는다.
    module BoundedTransport
      private

      def on_connect
        super
        @socket.extend(BoundedReads)
        @socket.kcsdk_reset_framing!
        @socket.io.extend(ReadDeadline)
      end

      # ⚠️ **지난 요청의 마감을 먼저 푼다** — 다시 쓰는 연결이면 `super` 가 보내기 전에 상대의 EOF 를 살피고, net-http
      # 0.11.1 부터 그 검사가 `read_nonblock` 이라(0.11.0 은 `eof?` 라 거치지 않았다) 지난 마감에 걸려 `Net::ReadTimeout`
      # 이 났다(`connection_reuse_spec` 의 놀던 연결 시험 · CI 최신 의존 레인 실측).
      def begin_transport(req)
        @socket.io.kcsdk_arm_deadline!(nil) if @socket&.io.respond_to?(:kcsdk_arm_deadline!)
        super
        @socket.kcsdk_reset_framing! if @socket.respond_to?(:kcsdk_reset_framing!)
        @socket.io.kcsdk_arm_deadline!(read_timeout) if @socket.io.respond_to?(:kcsdk_arm_deadline!)
      end

      # ── 프록시 CONNECT(`ConnectFraming`) — `connect` 가 소켓을 여는 두 자리. 상한은 CONNECT 응답을 나르는 소켓에만 걸고
      # 대상과의 TLS 소켓은 건드리지 않는다. ⚠️ `timeouted_connect` 는 net-http 0.9.0 에 생겼다 — gemspec 하한이다.

      # 연결마다 「이 `connect` 의 첫 `ssl_socket_connect`」를 되돌린다(keep-alive 가 끊긴 뒤 다시 열 때도 같다).
      def connect
        @kcsdk_connect_tls_pending = true
        super
      end

      # 평문 프록시 + HTTPS 대상 — net-http 는 이 TCP 소켓을 그대로 BufferedIO 로 감싸 CONNECT 응답을 읽는다.
      def timeouted_connect(conn_addr, conn_port)
        sock = super
        kcsdk_bound_connect(sock) if proxy? && use_ssl? && !@proxy_use_ssl
        sock
      end

      # TLS 프록시 + HTTPS 대상 — 이 `connect` 의 **첫** 호출이 프록시와의 TLS 소켓(CONNECT 응답을 나른다)이고, 둘째는
      # 대상과의 TLS 다. `@proxy_use_ssl` 은 `connect` 가 가르는 그 ivar 다(공개 읽기가 없다 — 모양은 핀으로 고정).
      def ssl_socket_connect(sock, timeout)
        first = @kcsdk_connect_tls_pending
        @kcsdk_connect_tls_pending = false
        result = super
        kcsdk_bound_connect(sock) if first && proxy? && use_ssl? && @proxy_use_ssl
        result
      end

      def kcsdk_bound_connect(sock)
        sock.extend(ConnectFraming)
        sock.kcsdk_arm_connect_framing!
      end

      # ── admin 응답 본문(`SETTLE`). faraday-net_http 는 `start` 블록 안에서 `request` 에 블록을 넘기고, 그 블록이 머리를
      # 저장한 뒤 net-http 의 `reading_body` 가 본문을 끝까지 읽는다 — 그 블록 앞에서 본문을 정하면 net-http 는 읽은
      # 응답(`@read`)의 소켓을 더 읽지 않는다. 정한 응답의 소켓은 닫는다(남은 바이트를 다음 요청이 읽지 않게).
      public

      def request(req, body = nil, &block)
        settle = Thread.current[SETTLE]
        return super unless settle && started?

        super do |res|
          kcsdk_settle(res, settle[:unread])
          block&.call(res)
        end
      end

      private

      def kcsdk_settle(res, unread)
        if res.code.to_i >= 300
          kcsdk_keep(res, Http.read_error_body(res) { @socket.close })
        elsif unread
          kcsdk_keep(res, String.new(encoding: Encoding::BINARY))
        end
      end

      # ⚠️ **net-http `HTTPResponse` 내부(`@body`·`@read`)에 기댄다** — 읽은 응답의 `body` 는 소켓을 다시 읽지 않고 `@body`
      # 를 돌려준다. 모양은 `admin_response_body_spec` 의 핀이 고정한다.
      def kcsdk_keep(res, body)
        res.instance_variable_set(:@body, body)
        res.instance_variable_set(:@read, true)
        @socket.close
      end
    end

    # 표준 `:net_http` 어댑터의 설정 블록 — 커넥션을 짓기 직전 그 `Net::HTTP` 인스턴스의 싱글턴에 `BoundedTransport` 를
    # prepend 한다. 프록시 인자·연결 조립은 어댑터가 그대로 하고(원판 `net_http_connection`), 프록시·keep-alive 경로는
    # `http_framing_pins_spec` 이 고정한다.
    # ⚠️ `ignore_eof = false` — net-http 0.10 의 기본(true)은 `Content-Length` 보다 짧게 끝난 본문(서버가 중간에 닫았다)을
    # 오류 없이 그 조각으로 돌려준다. 그러면 다 오지 않은 응답이 「끝까지 왔지만 못 읽는 응답」(AuthError)으로 읽혔다(독립
    # 레그 실측 — token_response_class_spec 의 「closed mid-body」). false 면 EOFError 로 실패해 TransportError 다.
    BOUND_CONNECTION = lambda do |http|
      http.ignore_eof = false
      http.singleton_class.prepend(BoundedTransport)
    end
    # 연결을 다시 쓰는 `:net_http` 어댑터(등록부 ruby-connection-per-request) — 표준 어댑터는 요청마다 `Net::HTTP.new` +
    # `start { }` 로 TCP(·TLS)를 열고 닫는다. 이것은 끝난 `Net::HTTP` 를 이 어댑터 인스턴스(= Faraday 연결 하나)의 풀에
    # 돌려놓는다. 꺼내고 돌려놓는 것만 잠근다(한 `Net::HTTP` 는 한 번에 한 스레드). 유휴는 대상마다 `IDLE_PER_TARGET` 까지,
    # `close` 가 닫고, fork 한 자식은 부모의 풀을 닫지 않고 버린다(TLS 종료 바이트를 부모의 연결에 쓰지 않게).
    # 다시 쓰기 전 판정은 net-http 의 `begin_transport` 다 — `keep_alive_timeout`(2 초) 넘게 놀았거나 상대가 닫았으면(EOF)
    # 보내기 전에 새로 연다. 보낸 뒤 끊기면 어떤 메서드도 다시 보내지 않는다 — 원판 `configure_request` 가 요청마다
    # `max_retries = 0` 이다(POST 는 아홉 공통 · `reused.?conn.*post`). 오류로 끝난 요청의 연결은 돌려놓지 않는다.
    # ⚠️ 본문이 없는 응답(1xx · 204 · 205 · 304 · HEAD)의 연결도 돌려놓지 않는다 — net-http 는 그 뒤 바이트를 읽지 않아,
    # 서버 · 프록시가 덧붙인 바이트를 다음 요청이 제 응답으로 읽었다(`connection_reuse_spec`).
    # ⚠️ `Net::HTTP` 의 하위 클래스가 아니다(위 `BoundedTransport` 주석) — 어댑터의 하위 클래스다.
    class ReusingAdapter < Faraday::Adapter::NetHttp
      IDLE_PER_TARGET = 16
      BODYLESS = [204, 205, 304].freeze

      def initialize(...)
        super
        @kcsdk_lock = Mutex.new
        @kcsdk_idle = {}
        @kcsdk_pid = Process.pid
      end

      def connection(env)
        return super unless block_given?

        target = [env[:url].scheme, env[:url].hostname, env[:url].port]
        http = kcsdk_checkout(target)
        http ? configure_request(http, env[:request]) : (http = build_connection(env))
        result = yield http
        status = env.status.to_i
        bodyless = env[:method] == :head || status < 200 || BODYLESS.include?(status)
        bodyless ? kcsdk_finish(http) : kcsdk_checkin(target, http)
        result
      rescue Exception # rubocop:disable Lint/RescueException -- 어떤 실패든 그 연결은 풀로 돌아가지 않는다
        kcsdk_finish(http)
        raise
      end

      def close
        idle = @kcsdk_lock.synchronize do
          forked = kcsdk_forked?
          (forked ? [] : @kcsdk_idle.values.flatten).tap { @kcsdk_idle = {} }
        end
        idle.each { |http| kcsdk_finish(http) }
        super
      end

      private

      # 원판은 `http.start { }` 블록 안에서 보내 블록이 끝나면 연결을 닫는다 — 여기서는 열려 있지 않을 때만 연다.
      def request_with_wrapped_block(http, env, &block)
        http.start unless http.started?
        http.request(create_request(env)) do |response|
          save_http_response(env, response)
          response.read_body(&block) if block
        end
      end

      def kcsdk_checkout(target)
        @kcsdk_lock.synchronize do
          @kcsdk_idle = {} if kcsdk_forked?
          @kcsdk_idle[target]&.pop
        end
      end

      def kcsdk_checkin(target, http)
        surplus = @kcsdk_lock.synchronize do
          next nil if kcsdk_forked?

          idle = (@kcsdk_idle[target] ||= [])
          idle.size < IDLE_PER_TARGET ? (idle.push(http) && nil) : http
        end
        kcsdk_finish(surplus)
      end

      # 잠근 채 부른다. 자식에서 처음 부르면 pid 를 옮겨 적는다 — 그 뒤로는 자식 자신의 풀이다.
      def kcsdk_forked?
        return false if @kcsdk_pid == Process.pid

        @kcsdk_pid = Process.pid
        true
      end

      def kcsdk_finish(http)
        http.finish if http&.started?
      rescue StandardError
        nil
      end
    end

    # TLS 신뢰 앵커 · 클라이언트 신원(`Config#tls_*`)을 Faraday `ssl:` 옵션으로 — 어댑터의 `configure_ssl` 이 짓는
    # `Net::HTTP` 마다 `cert_store` · `cert`(+ 나머지 사슬) · `key` 로 건다. 미설정이면 빈 해시(오늘 동작 그대로).
    # ⚠️ CA 는 `ca_file:` 이 아니라 그 CA 만 든 `cert_store:` 다 — faraday-net_http 는 `cert_store` 가 없으면 시스템
    # 기본 경로를 읽은 저장소를 늘 넣고, `ca_file` 은 OpenSSL 이 그 저장소에 **더한다**(기본 신뢰 + CA). 계약은
    # 「CA 가 기본 신뢰를 대신한다」다. 검증은 켠 채다(`verify` 는 건드리지 않는다 — 기본 VERIFY_PEER + 호스트 검증).
    # 연결 재사용 풀은 어댑터 인스턴스 = Faraday 연결 하나(= 설정 하나)의 것이라 설정이 다른 연결과 섞이지 않는다.
    # 읽을 수 없는 PEM 은 필드 이름만 싣는 ConfigError 다(원인을 끊는다 — OpenSSL 메시지가 입력을 인용할 수 있다).
    module TlsOptions
      module_function

      def of(config)
        opts = {}
        opts[:cert_store] = store(config.tls_ca_file) if config.tls_ca_file
        opts.merge!(identity(config.tls_client_cert, config.tls_client_key)) if config.tls_client_cert
        opts
      end

      def store(ca_file)
        OpenSSL::X509::Store.new.tap { |s| s.add_file(ca_file) }
      rescue OpenSSL::OpenSSLError, SystemCallError, IOError
        raise ConfigError, "tls_ca_file could not be loaded as PEM certificates", cause: nil
      end

      def identity(cert_file, key_file)
        certs = OpenSSL::X509::Certificate.load(File.binread(cert_file))
        key = OpenSSL::PKey.read(File.binread(key_file || cert_file))
        raise OpenSSL::X509::CertificateError if certs.empty?

        { client_cert: certs, client_key: key }
      rescue OpenSSL::OpenSSLError, ArgumentError, SystemCallError, IOError
        raise ConfigError, "tls_client_cert/tls_client_key could not be loaded as a PEM certificate and key",
              cause: nil
      end
    end
    private_constant :BoundedReads, :ConnectFraming, :ReadDeadline, :BoundedTransport, :BOUND_CONNECTION,
                     :ReusingAdapter, :TlsOptions

    module_function

    def build(config, base_url: nil)
      Faraday.new(
        url: base_url,
        headers: { "User-Agent" => "keycloak-sdk-ruby/#{VERSION}" },
        request: { timeout: config.read_timeout, open_timeout: config.connect_timeout },
        ssl: TlsOptions.of(config)
      ) do |f|
        yield f if block_given?
        f.adapter ReusingAdapter, &BOUND_CONNECTION
      end
    end

    # Sends one request and reads the body only up to `max_bytes` — **regardless of status** (the same goes for a
    # huge body on an error response). The `body` of the returned response is the bytes read (a BINARY string). Past
    # the cap it is a `TransportError` at once, and the connection is closed.
    #
    # ⚠️ The check is made **before appending** a chunk — the buffer never exceeds the cap, and a chunk that would
    # cross it is not copied. The read size is not the SDK's to choose: net-http reads 16 KiB
    # (`Net::BufferedIO::BUFSIZE`) at a time from the socket and hands it over, so at the moment of the check what is
    # in hand is at most the cap + one chunk (16,384 bytes). The buffer grows only as much as is read (it is not
    # allocated to the cap up front).
    # ⚠️ Looking only at `Content-Length` misses a response whose header is absent or false — the check uses the
    # running total.
    # ⚠️ A json response middleware on `conn` judges nothing here: it parses the streamed body's placeholder, which
    # is always empty — after the adapter forced it to the declared charset (faraday-net_http `encoded_body`). A
    # charset Ruby keeps as a dummy encoding (utf-16 · utf-32 · utf-7 · iso-2022-jp) makes the placeholder's `strip`
    # raise, so a usable token labelled `charset=utf-16` was a TransportError (measured 2026-11-11, every lane). Its
    # `Faraday::ParsingError` carries the response the body was streamed for; the caller judges the body
    # (`TokenResponse`).
    #
    # The response's Content-Type lines as sent (`CONTENT_TYPE_LINES` — before net-http trims them) ride along in the
    # env for `TokenResponse.decode_token`; nil when no SDK socket read the head (another adapter, WebMock).
    def read_capped(conn, method, url, max_bytes:, what:, body: nil, headers: {})
      buf = String.new(encoding: Encoding::BINARY)
      head = {}
      resp = BoundedReads.noting_head(head) do
        conn.run_request(method, url, body, IDENTITY.merge(headers)) do |req|
          req.options.on_data = proc do |chunk, _received|
            over = buf.bytesize + chunk.bytesize > max_bytes
            raise TransportError, "#{what} response exceeds #{max_bytes} bytes" if over

            buf << chunk
          end
        end
      rescue Faraday::ParsingError => e
        raise unless e.response.is_a?(Faraday::Response)

        e.response
      end
      resp.env.body = buf
      resp.env[CONTENT_TYPE_LINES] = head[:lines]
      resp
    end

    # During the transport of one admin request, lets that response's body be settled (`SETTLE`) — with `unread`
    # it is a facade write, so a 2xx body is not read.
    def settling(unread)
      previous = Thread.current[SETTLE]
      Thread.current[SETTLE] = { unread: unread }
      yield
    ensure
      Thread.current[SETTLE] = previous
    end

    # Holds a body of status 300 or above only up to `TOKEN_RESPONSE_MAX_BYTES` — when a piece that crosses the cap
    # arrives, it stops reading and truncates at the cap (it does not reject: the status has already decided the
    # error). net-http hands over 16 KiB at a time, so what is in hand is at most the cap + one chunk.
    # ⚠️ It calls the block (closing the socket) before cutting off — net-http's chunked read tries to read that
    # chunk's CRLF in `ensure`, so against a server that stalled mid-chunk it waited until the read timeout even after
    # the cut (losing the status, as a TransportError). Of the IOErrors that read raises on the closed socket, only
    # the ones after the cut are swallowed.
    def read_error_body(res)
      buf = String.new(encoding: Encoding::BINARY)
      cut = false
      begin
        catch(:kcsdk_cut) do
          res.read_body do |chunk|
            buf << chunk
            next if buf.bytesize <= TOKEN_RESPONSE_MAX_BYTES

            cut = true
            yield
            throw :kcsdk_cut
          end
        end
      rescue IOError, SystemCallError
        raise unless cut
      end
      cut ? buf.byteslice(0, TOKEN_RESPONSE_MAX_BYTES) : buf
    end

    # Parses a `read_capped` body exactly as the connection's json middleware did (returns the response).
    # ⚠️ A string in the parsed value that is invalid UTF-8 is a parse failure (Faraday::ParsingError ←
    # JSON::ParserError — the same shape json 3 raises for an unpaired surrogate escape). It is not rewritten — such
    # a value turns into a raw exception as it passes through the SDK.
    # `check_utf8: false` leaves only the middleware's verdict — for `TokenResponse`, which judges the strings itself,
    # so that a 200 it cannot read is an AuthError, not this ParsingError. (Logout parses nothing: its status decides.)
    # `any_type: true` parses whatever the Content-Type says (none included) — for `TokenResponse.decode_token`.
    def decode_json(resp, check_utf8: true, any_type: false)
      (any_type ? ANY_JSON_RESPONSE : JSON_RESPONSE).on_complete(resp.env)
      return resp if !check_utf8 || utf8?(resp.body)

      begin
        raise JSON::ParserError, UNDECODABLE
      rescue JSON::ParserError => e
        raise Faraday::ParsingError.new(e, resp) # cause chain also like json 3's failure (ParsingError <- ParserError)
      end
    end

    # Whether every string in a parsed JSON value (keys included) is validly encoded. An unparsed body (BINARY) is
    # always true.
    # ⚠️ **The json version cannot prevent it** — even the locked json 3.0.2 takes raw invalid UTF-8 bytes (0xFF) as
    # is and yields an invalid string, and json 2.9–2.21 decodes even an unpaired **low** surrogate escape (\udc00)
    # that way (both measured). Every place such a string passes is a raw exception — the ArgumentError of the OAuth
    # code match (`match?`), the Encoding::CompatibilityError of the admin header (net-http `strip`), the
    # ArgumentError of ruby-jwt's base64.
    def utf8?(value)
      case value
      when String then value.valid_encoding?
      when Hash then value.all? { |k, v| utf8?(k) && utf8?(v) }
      when Array then value.all? { |v| utf8?(v) }
      else true
      end
    end
  end

  # 끝까지 온 토큰·introspection 응답의 해석(등록부 token-response-class-divergent · 판정 2026-11-10) — 세 그랜트 ·
  # `ClientCredentialsTokenProvider`(admin 의 자기 그랜트) · introspection 이 `Http.read_capped` 로 읽은 응답에 건다.
  #
  # `read_capped` 가 돌려준 응답은 **끝까지 왔다** — 다 오지 않은 응답(네트워크 실패 · 타임아웃 · 1 MiB 상한 초과 · 깨진 틀 ·
  # `Content-Length` 보다 짧게 끊긴 본문 — 그것은 `BOUND_CONNECTION` 의 `ignore_eof = false` 덕이다)은 거기서 이미
  # TransportError 다. 그러니 여기서 못 읽는 것은 IdP 가 낸 쓸 수 없는 답이다:
  #   · 본문은 헤더가 무엇이든(없어도) JSON 규칙(`Http.decode_json(any_type: true)`)으로 읽는다. 오류가 아닌 200 은 미디어
  #     타입이 정확히 `application/json` 일 때만 받고(`json_type?`), 그 본문이 해석되지 않거나 해석한 문자열이 UTF-8 이
  #     아니면(RFC 8259 §8.1 — `Http.utf8?` 의 까닭) `AuthError`(`… response is not valid JSON` · `… is not valid UTF-8`).
  #     전에는 `Faraday::ParsingError` 가 경계에서 TransportError 였다.
  #   · 그 밖의 상태(201–299 도 — 성공은 200 하나다, 등록부 token-success-status-range-divergent)의 본문이 그러면 날
  #     바이트로 되돌린다 — 판정은 상태가 한다(JSON 이 아닌 오류 본문과 같다 · 못 읽는 본문의 OAuth 코드는 쓰지 않는다).
  #   · 성공 상태라도 읽힌 본문이 OAuth `error` 를 실었으면(`oauth_error`) 레인은 그 오류 상태처럼 실패한다.
  # 이 판정은 선언된 charset 을 보지 않는다(RFC 8259 §11 — application/json 에는 효과가 없다). 커넥션의 json 미들웨어가
  # utf-16 · utf-32 같은 charset 에서 스트리밍 본문의 자리표시를 파싱하다 낸 실패는 `Http.read_capped` 가 받아낸다(2026-11-11 —
  # 전에는 그것이 이 규칙보다 먼저 TransportError 였다). logout 은 본문을 해석하지 않아 이 규칙 밖이다 — 204 만 성공이다
  # (등록부 logout-2xx-html-false-success · 판정 2026-11-12).
  # ⚠️ 해석 실패는 `RedactedCause` 로만 단다 — `Faraday::ParsingError#inspect` 는 요청(클라이언트 시크릿)까지 찍는다. 메시지는
  # 상수 문장이다(본문을 싣지 않는다). ⚠️ 공개 API 를 늘리지 않으려고 `Http` 의 모듈 함수가 아니라 비공개 상수다.
  module TokenResponse
    module_function

    # Sends a token grant and reads its response (`Http.read_capped`) — a lower exception raised meanwhile is a response
    # that did not arrive: net-http 0.10's response header validation raises an ArgumentError that Faraday does not
    # convert, and the grant boundary's last rescue called it "unusable token response" (AuthError — measured
    # 2026-11-11; introspect · logout · admin were TransportError since #798). Only what fails after the read is the
    # boundary's.
    def read(conn, url, body:, headers:)
      Http.read_capped(conn, :post, url, body: body, headers: headers,
                                         max_bytes: Http::TOKEN_RESPONSE_MAX_BYTES, what: "token")
    rescue Error, Faraday::Error
      raise
    rescue StandardError => e
      raise TransportError, "token endpoint transport error: #{RedactedCause.describe(e)}", cause: RedactedCause.new(e)
    end

    # 시크릿이 설정됐는가 — nil 과 정확히 "" 는 없다(공백뿐인 값은 시크릿이다). `Config` 의 tls_client_auth 검사와 요청
    # 모양이 이것 하나를 쓴다.
    def secret?(secret)
      !(secret.nil? || secret == "")
    end

    # 토큰 엔드포인트 요청(세 그랜트 · `ClientCredentialsTokenProvider`)의 클라이언트 인증 — [머리, 본문에 더할 필드].
    # 시크릿이 있으면 HTTP Basic(id·secret 을 각각 form-url-encode 한 뒤 base64 — RFC 6749 §2.3.1)이고 본문에는 싣지
    # 않는다(등록부 client-credentials-implemented-twice). 없으면(기본 방식의 공개 클라이언트 · tls_client_auth) 머리 없이
    # `client_id` 를 본문에 싣는다 — Keycloak 26.6 의 x509 클라이언트는 Basic `id:`(빈 암호)를 400 "Missing client_id
    # parameter" 로 거부했다(실측 · 예전 모양).
    # private_key_jwt 는 시크릿이 없으므로(Config 가 함께 두기를 거부한다) 머리 없이 `client_form` 의 단언 필드를 싣는다.
    def client_auth(config)
      return [{}, client_form(config)] unless secret?(config.client_secret)

      pair = [config.client_id, config.client_secret].map { |v| URI.encode_www_form_component(v) }.join(":")
      [{ "Authorization" => "Basic #{Base64.strict_encode64(pair)}" }, {}]
    end

    # introspection · logout 본문의(그리고 시크릿 없는 토큰 요청의) 클라이언트 필드 — `client_id` 와, private_key_jwt 면 그
    # 요청마다 새로 서명한 `client_assertion_type` · `client_assertion`(aud 는 SDK 의 issuer — frontend_url 이 있으면 그
    # 공개 주소), 시크릿이 있을 때만 `client_secret`(예전에는 nil 시크릿이 Faraday 의 인코더에서 맨 `client_secret` 키로
    # 나갔다).
    def client_form(config)
      form = { client_id: config.client_id }
      auth = config.client_authentication
      if auth.is_a?(PrivateKeyJwt)
        form.merge!(auth.__send__(:form_fields, config.client_id, OidcEndpoints.from_config(config).issuer))
      elsif secret?(config.client_secret)
        form[:client_secret] = config.client_secret
      end
      form
    end

    # 그랜트 폼에서 보내지 않는 값(nil · 공백뿐인 문자열)을 뺀 폼 — 그래서 빈 scope 는 매개변수째 빠진다. 두 그랜트가 같다.
    def sendable_form(form)
      form.reject { |_, v| v.nil? || v.to_s.match?(/\A[[:space:]]*\z/) }
    end

    # 200 응답의 미디어 타입이 `application/json` 이 아닐 때의 메시지 끝 — `what` 은 "token" · "introspection". 받은 값은
    # 싣지 않는다.
    NOT_JSON_TYPE = "response Content-Type is not application/json"

    # 토큰 엔드포인트의 응답(세 그랜트 · `ClientCredentialsTokenProvider`)과 introspection 의 응답(`what: "introspection"`) —
    # Content-Type 이 판정을 바꾸지 않는다: 본문은 헤더가 무엇이든(없어도) JSON 으로 읽어 200 이 아닌 상태와 OAuth `error` 를
    # 실은 200 은 그 본문의 코드를 싣고(호출부의 상태 · `names_error?` 검사), 그 밖의 200 은 미디어 타입이 정확히
    # `application/json` 일 때만 읽는다(`json_type?` — 아니면 코드 없는 AuthError, 받은 값은 싣지 않는다). ⚠️ 전에는 JSON 콘텐츠
    # 타입(`/\bjson$/`)에서만 읽어 `text/plain` · 헤더 없는 400 · 201 · 503 과 200 의 `invalid_grant` 가 `oauth_error` 에 실리지
    # 않았다(실측 main 9b1b097d — `token_content_type_spec.rb`). introspection 도 그랬고 200 의 거부는 「introspection response is
    # not a JSON object」 였다(`APPLICATION/JSON` 의 활성 응답까지 — 정규식이 대소문자를 가렸다. 실측 main 7d942fe2 —
    # `introspection_content_type_spec.rb`).
    #
    # ⚠️ **쓸 수 없는 본문**(batch r) — 해석되지 않거나(json 3 은 짝 없는 서로게이트 이스케이프도 여기다), 해석한 문자열이
    # UTF-8 이 아니거나, 어느 객체가(어느 깊이든 · 배열 안도) 같은 멤버 이름을 두 번 이상 쓰면(`repeated_member_name?` —
    # 이스케이프를 푼 이름으로 비교) 날 바이트로 되돌린다: 그래서 어느 상태에서든 그 본문의 `error` 는 코드도 오류 응답의
    # 표시도 아니다(r5 · y3 · x1 · r3 — 400 은 상태가 판정하고 코드 칸은 빈다). 200 은 Content-Type 을 먼저 보고(R3) 그다음
    # `unreadable` 의 순서대로 거부한다 — 날 바이트가 UTF-8 이 아니면 무엇이 더 틀렸든 `… response is not valid UTF-8`, 그다음
    # `… is not valid JSON` · `… names a member more than once`(이름도 값도 싣지 않는다). ⚠️ 수정 전에는 반복된 이름의
    # 200 을 lockfile 의 json 3.2.0 이 우연히 거부했을 뿐이다(그 메시지는 「not valid JSON」 이었고 json 2.x 에서는
    # 마지막 값의 토큰 · `active` 를 썼다 — main aa0a5339 실측 · lane-cells r1 r2 s2 v1).
    #
    # ⚠️ **id_token 의 상한**(묶음 s 계약 E1 · 등록부 exchange-id-token-preparsed) — 토큰 응답(`what: "token"` — 세 그랜트 ·
    # 공급자 · admin 의 자기 그랜트, introspection 은 아니다)의 그 밖의 200 이 실은 `id_token` 이 문자열이고 그 바이트가 검증기의
    # 상한(`JwtValidator::JWT_MAX_BYTES` — 같은 `bytesize >`)을 넘으면 코드 없는 `AuthError`(「token response id_token exceeds
    # 256000 bytes」)다 — 기대 nonce 가 있든 없든, 토큰을 쓰거나 검증기가 그것을 풀기 전에. 없거나 null 이거나 문자열이 아니면
    # 이 규칙이 아니다. 수정 전에는 nonce 없는 그랜트가 그 응답의 토큰을 돌려줬고(공급자는 캐시했고 admin 은 요청을 보냈다), nonce
    # 가 있는 교환은 검증기의 「invalid id_token: … token exceeds 256000 bytes」 였다(실측 — `id_token_cap_spec.rb`).
    def decode_token(resp, what: "token")
      raw = resp.body
      tail, lower = unreadable(resp)
      resp.env.body = raw if tail
      return resp if resp.status != 200 || names_error?(resp.body)
      raise AuthError, "#{what} #{NOT_JSON_TYPE}" unless json_typed?(resp)
      raise AuthError, "#{what} response #{tail}", cause: lower && RedactedCause.new(lower) if tail

      refuse_over_cap_id_token!(resp.body, what)
      resp
    end

    # 해석한 토큰 응답(`what: "token"` — introspection 은 아니다)의 `id_token` 이 문자열이고 그 바이트가 `id_token_cap` 을
    # 넘으면 코드 없는 AuthError(E1) — 값을 풀지 않는다.
    def refuse_over_cap_id_token!(body, what)
      return unless what == "token"

      id_token = body["id_token"] if body.is_a?(Hash)
      return unless id_token.is_a?(String) && id_token.bytesize > id_token_cap

      raise AuthError, "token response id_token exceeds #{id_token_cap} bytes"
    end

    # 검증기의 상한 그 상수(비공개 상수라 공개 표면을 늘리지 않고 읽는다 — `jwt_validator.rb` 는 이 파일 뒤에 읽힌다).
    def id_token_cap = JwtValidator.const_get(:JWT_MAX_BYTES)

    # 200 의 미디어 타입 판정 — net-http 가 다듬은 값과, SDK 소켓이 읽은 머리의 Content-Type 줄 하나하나의 날 값
    # (`Http.read_capped` 가 env 에 단다 — 없으면 nil)이 **모두** `json_type?` 여야 한다(R5: VT · FF · NUL · CR 은 다듬지 않는다).
    # ⚠️ 앞의 것이 RFC 9110 §5.3 이 합친 필드 값이다 — net-http 는 Content-Type 줄 전부를 받은 순서대로 ", " 로 잇는다
    # (`Net::HTTPHeader#[]` · `each_header` 의 `join(', ')` — 묶음 t 실측: 두 줄이면 `application/json, text/plain`). 그래서 줄이
    # 둘 이상이면 그 값에 쉼표가 있어 `json_type?` 가 거부한다(C1). 날 줄 검사는 그 위에 R5 의 다듬기 차이만 더한다.
    def json_typed?(resp)
      json_type?(resp.headers["Content-Type"]) && Array(resp.env[CONTENT_TYPE_LINES]).all? { |line| json_type?(line) }
    end

    # Content-Type 값의 미디어 타입(첫 `;` 앞, 앞뒤 SP · HTAB 를 뺀 것)이 ASCII 대소문자를 무시해 정확히 `application/json`
    # 인가 — 헤더가 없으면(nil) 아니다. ⚠️ `strip` · `casecmp?` 를 쓰지 않는다 — `strip` 은 VT · FF · NUL 도 빼고, 유니코드 접기는
    # `ı`(U+0131) 같은 글자를 맞출 수 있다(세 레인이 같은 판정이어야 한다). 바이트로 비교한다(`b` — 잘못된 인코딩의 헤더도 예외 없이).
    # ⚠️ 공백 깎기에 정규식을 쓰지 않는다 — `[ \t]+\z` 는 탭이 길게 이어진 값에서 제곱 시간이다(CodeQL rb/polynomial-redos).
    # 인덱스 루프는 값의 길이에 선형이다.
    # ⚠️ **값의 어디든 쉼표가 있으면 아니다**(묶음 t C1 · 등록부 content-type-duplicate-divergent) — 첫 `;` 뒤도, 인용된 매개변수
    # 안도(`application/json; x="a,b"`). 두 번 온 Content-Type 은 합쳐 쉼표를 품고, 한 줄의 목록도 같은 모양이다. 인용 문자열을
    # 읽지 않는다 — 그것이 판정이다. 전에는 첫 `;` 앞만 봐 `application/json; charset=utf-8, text/plain`(D8)과 D9 를 받았다.
    def json_type?(content_type)
      bytes = content_type.to_s.b
      return false if bytes.include?(",")

      first = 0
      last = bytes.index(";") || bytes.bytesize
      first += 1 while first < last && ows?(bytes.getbyte(first))
      last -= 1 while last > first && ows?(bytes.getbyte(last - 1))
      bytes.byteslice(first, last - first).downcase(:ascii) == "application/json"
    end

    # HTTP 의 OWS — SP(0x20) · HTAB(0x09)만.
    def ows?(byte) = [0x20, 0x09].include?(byte)

    # The OAuth `error` a decoded body carries as a code candidate — the String when the body is a JSON object whose
    # `error` is a non-empty String, else nil. What is carried is `OAuthErrorCode.carried`'s.
    def oauth_error(body)
      error = body["error"] if body.is_a?(Hash)
      error if error.is_a?(String) && !error.empty?
    end

    # Whether a decoded body names an OAuth error — a JSON object whose `error` is present and neither null nor "": a
    # number, an object, an array or a boolean names one too, with no code (`oauth_error` is nil — registry
    # token-response-residual-divergence A; it was ignored and the token or `active` beside it used). A status the lane
    # accepts as success does not make such a body a success (registry auth-2xx-error-code-divergent · the rule all nine
    # share): the three grants, the provider (the admin's own grant) and introspection fail as for an error status that
    # carries it — same class, message and code — before any other check of the body, and use nothing else in it (no
    # token returned or cached, no admin request, never active).
    def names_error?(body)
      return false unless body.is_a?(Hash)

      error = body["error"]
      !error.nil? && error != ""
    end

    # The grants' success rule — HTTP 200 alone (RFC 6749 §5.1; rack-oauth2 takes 201 too) — less a body that names an
    # OAuth `error`. The provider and introspection check the same status themselves: success is 200 in all nine
    # (registry token-success-status-range-divergent — any other status, another 2xx included, fails as an error status
    # does: no token returned or cached, no admin request, never active).
    def granted?(resp)
      resp.status == 200 && !names_error?(resp.body)
    end

    # 반복된 멤버 이름의 거부 메시지 끝(앞에 "token response " · "introspection response ") — 이름도 값도 싣지 않는다.
    REPEATED_NAME = "names a member more than once"

    # 못 쓰는 까닭(메시지의 끝) — nil(쓸 수 있다) · ["is not valid UTF-8", nil] · ["is not valid JSON", 해석 실패 또는 nil] ·
    # [REPEATED_NAME, nil]. 이 순서가 판정의 순서다(아홉 언어의 「UTF-8 → 맨 앞 BOM → 0x00 → 서로게이트 → 반복된 이름」 — Ruby 는
    # 0x00 과 서로게이트를 파서가 가른다: json 은 날 0x00 과 짝 없는 high 를 모든 판에서, low 를 3.x 에서 거부하고 2.x 는 low 를
    # 잘못된 UTF-8 문자열로 둔다 — 실측). 반복된 이름은 해석 **전에** 날 바이트에서 본다 — 파서가 중복을 어떻게 다루는지와 무관하다.
    # ⚠️ UTF-8 은 **날 바이트**를 맨 먼저 본다 — 선언된 charset 이 아니라 바이트다. 해석을 먼저 하면 그 실패(0x00 · 서로게이트 ·
    # 깨진 문법 · 맨 앞 BOM)가 UTF-8 판정을 가려 UTF-8 이 아닌 200 이 「not valid JSON」 이었다(644f4c11 · main 1b6ac8b8 실측 —
    # `repeated_member_name_spec.rb` 의 「names not UTF-8 first」 48 칸 · 묶음 s L5 12 칸). 해석한 문자열도 본다(`Http.utf8?`) —
    # json 2.x 는 날 바이트가 UTF-8 인 짝 없는 low 서로게이트 이스케이프를 잘못된 문자열로 푼다.
    def unreadable(resp)
      raw = resp.body.to_s
      return ["is not valid UTF-8", nil] unless raw.b.force_encoding(Encoding::UTF_8).valid_encoding?
      return ["is not valid JSON", nil] if raw.b.start_with?(UTF8_BOM) # 맨 앞 BOM — JSON 이 아닌 본문과 같다(묶음 s N1 · N2)

      repeated = repeated_member_name?(raw)
      Http.decode_json(resp, check_utf8: false, any_type: true)
      return ["is not valid UTF-8", nil] unless Http.utf8?(resp.body)

      [REPEATED_NAME, nil] if repeated
    rescue Faraday::ParsingError => e
      ["is not valid JSON", e]
    end

    # UTF-8 의 바이트 순서 표시 — 본문의 맨 앞에 있으면 쓸 수 없다(`unreadable`). BOM 뒤가 이름을 두 번 쓰거나 `error` 를
    # 실어도 그렇다. json 판이 BOM 을 떼게 바뀌어도 그대로다.
    UTF8_BOM = [0xEF, 0xBB, 0xBF].pack("C*").freeze

    # 본문 전체가 JSON 값 하나이고 그 안의 어느 객체가(어느 깊이든 · 배열 안도) 같은 멤버 이름을 두 번 이상 쓰는가 — 이름은
    # JSON 이스케이프를 푼 뒤 비교한다(`a` 를 유니코드 이스케이프로 적은 `active` 도 `active` 다). 다른 객체의 같은 이름은
    # 반복이 아니다. 잘 짜이지 않은 본문(`not json` · 잘린 본문 · 값 둘)은 false — 이 가족이 아니고 해석이 판정한다.
    # 몸통은 `MemberNameScan`(파서에 중복을 묻지 않는다 — json 판과 무관하다).
    def repeated_member_name?(raw) = MemberNameScan.repeated?(raw)
  end

  # `TokenResponse.repeated_member_name?` 의 몸통 — 본문 하나에 인스턴스 하나(batch r).
  # ⚠️ 문자열을 아는 토크나이저다 — 정규식으로 본문을 훑지 않고, 해시로 디코드한 뒤 보지도 않는다(해시는 이미 중복을 접었다).
  # 객체 · 배열의 스택과 「이름 자리 / 값 자리」(`GRAMMAR`)를 따라가며, 백슬래시가 없는 이름은 그 바이트로, 있는 이름은 json
  # 자신의 문자열 디코더(`JSON.parse` — 본문을 읽을 바로 그 파서)로 풀어 객체마다의 이름 표에서 비교한다. 이름을 못 풀면 false
  # 다(그 본문은 해석에서 떨어진다). 숫자 · true · false · null 의 철자는 보지 않는다 — 해석이 본다(그 실패가 먼저 판정한다).
  # 주석(`/* */` · `//`)은 공백으로 넘긴다 — json 2.x 의 파서가 받으므로(3.x 는 거부해 해석이 먼저 떨어진다 · 실측 2026-12-04).
  class MemberNameScan
    # 상태 × 토큰 → 다음 상태. 토큰: 구두점 그대로 · `"`(문자열) · `1`(스칼라). 상태: :value · :first_value(`[` 뒤) ·
    # :key(`,` 뒤) · :first_key(`{` 뒤) · :colon · :after(값 뒤). `,` 뒤가 이름인지 값인지는 열린 것이 정한다(`comma`).
    GRAMMAR = {
      value: { "{" => :first_key, "[" => :first_value, '"' => :after, "1" => :after },
      first_value: { "{" => :first_key, "[" => :first_value, '"' => :after, "1" => :after, "]" => :after },
      key: { '"' => :colon }, first_key: { '"' => :colon, "}" => :after },
      colon: { ":" => :value }, after: { "," => :value, "}" => :after, "]" => :after }
    }.freeze
    PUNCT = { 0x7B => "{", 0x7D => "}", 0x5B => "[", 0x5D => "]", 0x3A => ":", 0x2C => "," }.freeze
    BLANK = [0x20, 0x09, 0x0A, 0x0D].freeze # JSON 공백
    SCALAR = Array.new(256) { |b| b.chr.match?(/[0-9A-Za-z+\-.]/) }.freeze
    # 따라가는 깊이의 상한 — json 의 기본 `max_nesting` 보다 깊은 본문은 해석이 거부하므로(2.9.1 – 3.2.0 모두 100 단계까지만
    # 받는다 · 실측) 그 너머는 false 로 넘긴다. 깊이마다 이름 표 하나를 쥐는 스택을 묶는다.
    DEPTH = 128

    def self.repeated?(raw) = new(raw.to_s.b).repeated?

    def initialize(text)
      @text = text
      @pos = 0
      @stack = [] # 열린 것 — 객체는 그 이름 표(Hash), 배열은 :array
      @found = false
      @slash = -1 # 다음 백슬래시의 위치(`string_end`)
    end

    # 본문 끝까지 잘 짜였고 반복된 이름을 찾았는가 — 찾은 뒤에도 끝까지 본다.
    def repeated?
      state = :value
      while (token = next_token)
        return finished?(state) if token == :end

        state = GRAMMAR[state][token] or return false
        state = step(state, token) or return false
        return false if @stack.size > DEPTH
      end
      false
    end

    private

    # 본문 끝 — 값 하나가 닫혔고 열린 것이 없을 때만 그 판정이다.
    def finished?(state) = @found && state == :after && @stack.empty?

    # 다음 토큰 — 구두점 · `"` · `1` · :end(공백 뒤 본문 끝), 잘 짜이지 않았으면 nil.
    def next_token
      return unless skip_blank

      byte = @text.getbyte(@pos)
      return :end unless byte
      return string_end && '"' if byte == 0x22

      token = PUNCT[byte] or return scalar_end && "1"
      @pos += 1
      token
    end

    # 토큰이 스택에 하는 일 — 다음 상태, 맞지 않으면 nil.
    def step(state, token)
      case token
      when "{", "[" then @stack << (token == "{" ? {} : :array)
      when "}", "]" then return unless close(token)
      when "," then return comma
      when '"' then return note_name(state)
      end
      state
    end

    # 닫는 괄호가 지금 열린 것과 맞을 때만 닫는다.
    def close(token)
      top = @stack.last
      @stack.pop if token == "]" ? top == :array : top.is_a?(Hash)
    end

    # 객체 안의 `,` 뒤는 이름, 배열 안은 값 — 맨 바깥의 `,` 는 nil.
    def comma
      top = @stack.last
      top.is_a?(Hash) ? :key : top && :value
    end

    # 이름 자리(:colon 으로 가는)의 문자열이면 그 객체의 이름 표에 넣는다 — 이미 있었으면 찾았다.
    def note_name(state)
      return state unless state == :colon

      key = member_name or return
      names = @stack.last
      @found ||= names.key?(key)
      names[key] = true
      state
    end

    # 방금 읽은 이름 리터럴(따옴표째) → 비교할 바이트. 이스케이프가 없으면 그 바이트, 있으면 json 이 푼 문자열의 바이트 — 못 풀면 nil.
    def member_name
      literal = @text.byteslice(@start, @pos - @start)
      return literal.byteslice(1, literal.bytesize - 2) unless @escaped

      JSON.parse(literal).b
    rescue JSON::ParserError
      nil
    end

    # JSON 공백과 주석을 넘긴 위치 — 닫히지 않은 주석 · 주석이 아닌 `/` 면 nil.
    def skip_blank
      while (byte = @text.getbyte(@pos))
        if BLANK.include?(byte)
          @pos += 1
        elsif byte != 0x2F
          break
        elsif !skip_comment
          return
        end
      end
      @pos
    end

    def skip_comment
      stop = case @text.getbyte(@pos + 1)
             when 0x2A then (ends = @text.byteindex("*/", @pos + 2)) && (ends + 2)
             when 0x2F then @text.byteindex("\n", @pos + 2) || @text.bytesize
             end
      stop && (@pos = stop)
    end

    # `@pos` 의 `"` 로 연 문자열의 끝 — 닫는 따옴표 뒤로 옮긴다(`@escaped` — 백슬래시가 있었나), 닫히지 않으면 nil.
    # ⚠️ 두 캐시가 선형을 지킨다: 닫는 따옴표 후보(`quote`)는 이스케이프가 그 너머로 넘길 때만, 다음 백슬래시(`@slash` — 본문
    # 전체에서 단조)는 지나쳤을 때만 다시 찾는다. 매번 둘 다 찾으면 백슬래시가 이어진 문자열 · 짧은 문자열이 많은 본문에서 제곱이다.
    def string_end
      @start = @pos
      @escaped = false
      pos = @pos + 1
      quote = nil
      loop do
        quote = @text.byteindex('"', pos) if quote.nil? || quote < pos
        return unless quote

        @slash = @text.byteindex("\\", pos) || @text.bytesize if @slash < pos
        break if @slash > quote

        @escaped = true
        pos = @slash + 2
      end
      @pos = quote + 1
    end

    def scalar_end
      stop = @pos
      stop += 1 while (byte = @text.getbyte(stop)) && SCALAR[byte]
      stop > @pos && (@pos = stop)
    end
  end
  private_constant :TokenResponse, :MemberNameScan
end
