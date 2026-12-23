# frozen_string_literal: true

require "securerandom"
require "uri"

module KeycloakSdk
  # 인가 요청 URL 조립(네트워크 없음) — rack-oauth2 2.3.0 의 `Client#authorization_uri` → `Util.redirect_uri` 가 만들던
  # 바이트 그대로다(그 gem 은 ActiveSupport 를 전역으로 실어 뺐다 — `spec/unit/require_footprint_spec.rb`). 규칙:
  # 빈 값(nil · false · 공백뿐인 String · 빈 Array 따위 — ActiveSupport `blank?`)은 빼고, 남은 `키=값` 을 CGI.escape
  # 꼴로 인코딩해(`A-Z a-z 0-9 _ . - ~` 밖의 바이트는 `%XX`, 공백은 `%20`) **문자열째 정렬해** `&` 로 잇고 엔드포인트의
  # 쿼리 뒤에 단다. 고정: `authorization_url_spec.rb`.
  # `extra`(호출자의 추가 매개변수 — `ExtraParams.check!` 를 지난 이름 → String)는 빈 값도 `키=` 로 싣는다.
  module AuthorizationUrl
    module_function

    def build(endpoint, params, extra = {})
      pairs = params.filter_map { |key, value| pair(key.to_s, value) unless blank?(value) }
      pairs.concat(extra.map { |name, value| pair(name, value) })
      uri = URI.parse(endpoint)
      uri.query = [uri.query, pairs.sort.join("&")].compact.join("&")
      uri.to_s
    end

    # 인가 요청의 scope — 정확한 openid 를 맨 앞에 한 번, 이어서 공백으로 나눈 토큰을 순서대로(빈 토큰·openid 제외). openid 가
    # 없으면 Keycloak 이 id_token 을 주지 않아 nonce 교환이 늘 실패했다. 아홉 언어가 같은 문자열을 낸다(Rust 는 openidconnect 가
    # 맨 앞에 붙인다). client_credentials 는 설정값 그대로다. ⚠️ `split(" ")` 은 awk 식 공백 분할(탭까지)이라 정규식으로 나눈다.
    def scope(scopes)
      ["openid", *scopes.flat_map { |s| s.to_s.split(/ /) }.reject { |t| t.empty? || t == "openid" }].join(" ")
    end

    # The `state` or `nonce` of one login: generated when nil, else the given value's text — never blank, and no Array
    # or Hash (an Array went out as `state[]=…`, which is no `state` to the server).
    def one_time_value(name, given)
      return SecureRandom.urlsafe_base64(24) if given.nil?
      if blank?(given) || blank?(given.to_s) || given.respond_to?(:each)
        raise ConfigError, "invalid #{name}: must be a non-blank string"
      end

      given.to_s
    end

    def pair(key, value)
      "#{escape(key)}=#{escape(value.to_s)}"
    end

    def escape(text)
      text.b.gsub(/[^a-zA-Z0-9_.\-~]/n) { |byte| format("%%%02X", byte.ord) }
    end

    def blank?(value)
      return value.match?(/\A[[:space:]]*\z/) if value.is_a?(String)

      value.respond_to?(:empty?) ? value.empty? : !value
    end
  end
  private_constant :AuthorizationUrl
end
