# frozen_string_literal: true

require "faraday"

module KeycloakSdk
  module Admin
    # admin 응답의 본문을 얼마나 읽는가 — 등록부 admin-response-body-unbounded. 요청 하나의 전송 동안 `Http` 의 net-http
    # 훅에 알린다: 300 이상의 본문은 상한에서 자르고(`raw` 커넥션의 요청도), 파사드 쓰기의 2xx 본문은 읽지 않는다.
    #
    # 쓰기는 응답 모양이 아니라 **요청에 단 표시**로 고른다 — `raw` 로 보낸 쓰기는 본문을 받아야 하고, 표시가 요청 옵션에
    # 있으니 다른 요청(토큰 공급자가 보내는 것 포함)에는 닿지 않는다. `BearerAuth` 뒤·어댑터 바로 앞에 선다.
    #
    # 그리고 읽은 JSON 본문을 **UTF-8 로** 넘긴다(`utf8_json!` — 등록부 ruby-admin-rest-charset). 커넥션의 json 미들웨어보다
    # 안쪽이라 그것이 해석하기 전이다. 파사드 읽기(요청에 단 `LIST` · `ONE` 표시)의 2xx 는 미디어 타입과 빈 본문을 먼저 가르고
    # 여기서 해석해 최상위 모양을 본다(`facade_json!`).
    class SettleBody < Faraday::Middleware
      UNREAD = :kcsdk_unread
      FACADE_READ = :kcsdk_facade_read
      # 커넥션의 json 미들웨어가 해석하는 미디어 타입 — 그 미들웨어의 `content_type:` 도 이것이다(`AdminClient#build_conn`).
      JSON_TYPE = /\bjson$/
      # 커넥션의 json 미들웨어와 같은 해석기(같은 파서 · 같은 옵션 · 실패는 `Faraday::ParsingError`)이되 Content-Type 을 보지
      # 않는다 — 파사드 읽기의 판정(`facade_json!`)이 먼저 했다.
      FACADE_JSON = Faraday::Response::Json.new(nil, content_type: [])
      # 쓰지 않는 파사드 읽기 본문의 해석 실패 — 상수 문장이다(본문을 싣지 않는다 · 경계는 클래스 이름만 싣는다).
      NOT_JSON_TEXT = "admin response is not application/json JSON text"
      # json 미들웨어의 `strip` 이 지우는 바이트(NUL · HTAB · LF · VT · FF · CR · SP) — 이것뿐인 본문에는 JSON 값이 없다.
      BLANK = [0x00, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20].freeze
      private_constant :FACADE_JSON, :NOT_JSON_TEXT, :BLANK

      # 파사드 쓰기가 요청에 다는 표시(`@conn.post(path, body, &MARK)`).
      MARK = ->(req) { req.options.context = (req.options.context || {}).merge(UNREAD => true) }
      # 파사드 읽기가 요청에 다는 표시 — 그 읽기가 쓰는 본문의 최상위 모양이다: 목록 읽기(`@conn.get(path, &LIST)`)는 배열,
      # get(`@conn.get(path, &ONE)`)은 객체. `raw` 로 보낸 요청에는 없다.
      LIST = ->(req) { req.options.context = (req.options.context || {}).merge(FACADE_READ => Array) }
      ONE = ->(req) { req.options.context = (req.options.context || {}).merge(FACADE_READ => Hash) }

      # 파사드가 보낸 요청인가 — 위 표시 셋 중 하나를 달았다(`raw` 로 보낸 요청에는 없다).
      def self.facade?(env)
        context = env.request.context
        context.is_a?(Hash) && (context.key?(UNREAD) || context.key?(FACADE_READ))
      end

      # 흘려 받는 요청(`on_data` — `raw` 호출자만 쓴다)은 정하지 않는다: 본문은 오는 대로 호출자에게 가고 Faraday 는 쥐지
      # 않는다. 정하면 어댑터가 읽은 응답을 다시 읽어 IOError(read_body called twice)였다.
      def call(env)
        return @app.call(env) if env.stream_response?

        context = env.request.context
        context = {} unless context.is_a?(Hash)
        response = Http.settling(context[UNREAD] == true) { @app.call(env) }
        utf8_json!(env)
        shape = context[FACADE_READ]
        facade_json!(env, response, shape) if [Array, Hash].include?(shape) && response.success?
        response
      end

      private

      # ⚠️ **파사드 읽기의 2xx 본문은 Content-Type 이 `application/json` 이고 비어 있지 않을 때만 쓴다.** 미디어 타입은 토큰
      # 응답과 같은 판정이다(`TokenResponse.json_typed?` — net-http 가 Content-Type 줄 전부를 ", " 로 이은 값에 쉼표가 어디든
      # 있으면 아니다, 첫 `;` 앞의 SP · HTAB 를 뗀 값이 ASCII 대소문자를 무시해 `application/json`, 헤더가 없으면 아니다). 본문보다
      # 먼저 본다. 0 바이트 · 공백만인 본문은 JSON 텍스트가 아니다(RFC 8259 §2 — json 미들웨어는 그것을 nil 로 넘겼다). 아니면
      # 본문이 `not json` 일 때와 같은 해석 실패(`Faraday::ParsingError` ← `JSON::ParserError`)다 — 경계(`Call#request`)가 같은
      # TransportError 로 옮긴다. 판정을 지난 본문은 여기서 json 미들웨어와 같은 해석기로 UTF-8 로 읽는다(그 미들웨어는 해석된
      # 본문을 다시 읽지 않는다 — String 만 읽는다). 수정 전 main f43ec4f5 실측(`admin_rest_charset_spec.rb`): `text/plain` ·
      # `application/jsonx` · 헤더 없음 · 쉼표를 품은 값은 본문 String 을, `application/problem+json` 은 해석한 값을, 빈 본문은
      # nil 을, `APPLICATION/JSON` · `application/json ;charset=utf-8` 은 해석하지 않은 String 을 돌려줬다.
      #
      # ⚠️ **해석한 최상위 값이 그 읽기의 모양(`shape` — 목록 Array · get Hash)이 아니어도 같은 해석 실패다**(묶음 w · 등록부
      # admin-json-null-2xx-divergent) — Keycloak 26.6 은 열 읽기 모두 그 모양으로 답한다. 수정 전 main 2c48156a 는 어떤 값이든
      # 그대로 돌려줬다(`null` 은 nil).
      # 목록은 원소도 본다(묶음 y3 · 등록부 admin-list-element-shape-divergent) — JSON 객체(Hash)가 아닌 원소(`nil` · 수 ·
      # 문자열 · 불리언 · 배열)가 하나라도 있으면 같은 해석 실패다. `raw` 는 표시가 없어 예전 그대로다.
      def facade_json!(env, response, shape)
        refuse!(response) unless TokenResponse.json_typed?(response) && !blank?(env.body)
        env.body = env.body.b.force_encoding(Encoding::UTF_8) unless JSON_TYPE.match?(media_type(env))
        FACADE_JSON.on_complete(env)
        refuse!(response) unless env.body.is_a?(shape) && (shape == Hash || env.body.all?(Hash))
      end

      # 바이트로 훑는다 — 선언된 charset 의 이름표와 무관하게, 복사 없이(첫 바이트가 대개 `[` · `{` 다).
      def blank?(body)
        body.to_s.each_byte.all? { |byte| BLANK.include?(byte) }
      end

      # json 미들웨어의 해석 실패와 같은 모양(원인 사슬까지)이다.
      def refuse!(response)
        raise JSON::ParserError, NOT_JSON_TEXT
      rescue JSON::ParserError => e
        raise Faraday::ParsingError.new(e, response)
      end

      # ⚠️ **JSON 본문은 선언된 charset 이 무엇이든 UTF-8 이다**(RFC 8259 §8.1 · §11 — application/json 에 charset 매개변수는
      # 정의되지 않았고 「붙여도 따르는 수신자에게 효과가 없다」). faraday-net_http 의 `encoded_body` 는 본문에 선언된 charset 의
      # 이름표를 단다(`force_encoding`) — Ruby 가 dummy 로 두는 utf-16 · utf-32 면 json 미들웨어의 `strip` 이 던져 UTF-8 `[]` 가
      # TransportError 였고(n1 · n3), utf-16le 면 json 이 UTF-16LE 바이트를 옮겨 써 `[]` 로 받았고(n2), iso-8859-1 같은 8 비트
      # charset 은 UTF-8 글을 깨진 글로 옮겼다(n5 — 수정 전 main f8b514c6 실측 · `admin_rest_charset_spec.rb`). 이름표만 UTF-8 로
      # 되돌린다 — 바이트는 그대로라 UTF-8 JSON 이 아닌 본문은 `not json` 본문과 같은 해석 실패다(n2 · n4). 그 미들웨어가 해석할
      # 본문만(같은 `JSON_TYPE` · 같은 「첫 `;` 앞」) 건드린다 — `raw` 로 받은 JSON 아닌 본문의 이름표는 그대로다.
      def utf8_json!(env)
        body = env.body
        return unless body.is_a?(String) && JSON_TYPE.match?(media_type(env))

        env.body = body.b.force_encoding(Encoding::UTF_8)
      end

      # Faraday 의 json 미들웨어와 같은 미디어 타입 — Content-Type 의 첫 `;` 앞(다듬지 않는다).
      def media_type(env)
        env.response_headers["Content-Type"].to_s.split(";", 2).first.to_s
      end
    end
    private_constant :SettleBody
  end
end
