# frozen_string_literal: true

require "uri"

module KeycloakSdk
  # 인가 요청 URL 조립(네트워크 없음) — rack-oauth2 2.3.0 의 `Client#authorization_uri` → `Util.redirect_uri` 가 만들던
  # 바이트 그대로다(그 gem 은 ActiveSupport 를 전역으로 실어 뺐다 — `spec/unit/require_footprint_spec.rb`). 규칙:
  # 빈 값(nil · false · 공백뿐인 String · 빈 Array 따위 — ActiveSupport `blank?`)은 빼고, 남은 `키=값` 을 CGI.escape
  # 꼴로 인코딩해(`A-Z a-z 0-9 _ . - ~` 밖의 바이트는 `%XX`, 공백은 `%20`) **문자열째 정렬해** `&` 로 잇고 엔드포인트의
  # 쿼리 뒤에 단다. Array 값은 `키[]=원소` 의 반복이다(ActiveSupport `Array#to_query`). 고정: `authorization_url_spec.rb`.
  module AuthorizationUrl
    module_function

    def build(endpoint, params)
      pairs = params.filter_map { |key, value| pair(key.to_s, value) unless blank?(value) }
      uri = URI.parse(endpoint)
      uri.query = [uri.query, pairs.sort.join("&")].compact.join("&")
      uri.to_s
    end

    def pair(key, value)
      return value.map { |item| pair("#{key}[]", item) }.join("&") if value.is_a?(Array)
      return escape(key) if value.nil?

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
