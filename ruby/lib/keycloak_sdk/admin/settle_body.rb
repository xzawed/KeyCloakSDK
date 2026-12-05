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
    # 안쪽이라 그것이 해석하기 전이다.
    class SettleBody < Faraday::Middleware
      UNREAD = :kcsdk_unread
      # 커넥션의 json 미들웨어가 해석하는 미디어 타입 — 그 미들웨어의 `content_type:` 도 이것이다(`AdminClient#build_conn`).
      JSON_TYPE = /\bjson$/

      # 파사드 쓰기가 요청에 다는 표시(`@conn.post(path, body, &MARK)`).
      MARK = ->(req) { req.options.context = (req.options.context || {}).merge(UNREAD => true) }

      # 흘려 받는 요청(`on_data` — `raw` 호출자만 쓴다)은 정하지 않는다: 본문은 오는 대로 호출자에게 가고 Faraday 는 쥐지
      # 않는다. 정하면 어댑터가 읽은 응답을 다시 읽어 IOError(read_body called twice)였다.
      def call(env)
        return @app.call(env) if env.stream_response?

        context = env.request.context
        response = Http.settling(context.is_a?(Hash) && context[UNREAD] == true) { @app.call(env) }
        utf8_json!(env)
        response
      end

      private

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
