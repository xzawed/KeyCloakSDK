# frozen_string_literal: true

require "rack/oauth2"
require "securerandom"
require "digest"
require "base64"
require "uri"

module KeycloakSdk
  # Authentication facade. The authorization URL (PKCE) is built with rack-oauth2, while the three grants ·
  # introspection (RFC7662) · logout are sent directly on the SDK's Faraday connection — the token response body has
  # to be read only up to the cap, but rack-oauth2 reads it whole on its own connection.
  # ⚠️ That is why `Rack::OAuth2.http_config` is not set — it is global and whoever sets it first wins
  # (`@@http_config ||= block`), so for the SDK it would be useless and would only discard the block the host app
  # sets later ("is left to the host" in `auth_client_spec`).
  # It implements TokenProvider (for direct use), but admin uses a separate caching ClientCredentialsTokenProvider (§4).
  class AuthClient
    include TokenProvider

    # The shape of an OAuth error code — kept for 1.x (`yard diff`); what is carried is `OAuthErrorCode.carried`'s call.
    OAUTH_CODE = OAuthErrorCode::SHAPE

    # The grant parameters that are secrets — with the client secret, what an echoed `error` is compared against.
    SENT_SECRETS = %i[refresh_token code code_verifier].freeze

    def initialize(config:, http:, jwt_validator:)
      @config = config
      @http = http
      @jwt_validator = jwt_validator
      @endpoints = OidcEndpoints.from_config(config)
    end

    # The start URL of a PKCE (S256) authorization-code flow. `redirect_uri` must be an absolute URI without a fragment
    # that Keycloak can parse (RFC 6749 §3.1.2 · RFC 3986 §2, `RedirectUri.check!`) — anything else raises ConfigError
    # before the verifier is generated. A value that is not a String is turned into one with `to_s`, as before (a `URI`
    # object works; nil does not); the String checked is the String sent, exactly as given — pass the same value to
    # `exchange_code`.
    def create_authorization_request(redirect_uri:, scopes: nil, state: SecureRandom.urlsafe_base64(24),
                                     nonce: SecureRandom.urlsafe_base64(24))
      redirect_uri = RedirectUri.check!(redirect_uri)
      verifier = SecureRandom.urlsafe_base64(64)
      challenge = Base64.urlsafe_encode64(Digest::SHA256.digest(verifier), padding: false)
      params = {
        scope: (scopes || @config.scopes).join(" "),
        state: state,
        nonce: nonce,
        code_challenge: challenge,
        code_challenge_method: :S256
      }
      url = oauth_client(redirect_uri: redirect_uri).authorization_uri(params)
      AuthorizationRequest.new(url: url.to_s, state: state, code_verifier: verifier, nonce: nonce)
    end

    # When `expected_nonce` is given (the nonce create_authorization_request always returns), the response's id_token
    # goes through hardened validation against the realm JWKS — signature · iss · aud (client_id) · exp · typ ("ID") ·
    # azp (client_id), the check `validate_id_token` runs — before its nonce claim is compared: OIDC nonce replay
    # protection. Mismatch, absence and validation failure are all rejected (fail-closed). When omitted, id_token
    # validation is skipped (common to the eight languages — exchange does not make the nonce mandatory).
    def exchange_code(code:, code_verifier:, redirect_uri:, expected_nonce: nil)
      token_set = token_request("authorization_code exchange",
                                { grant_type: "authorization_code", code: code, redirect_uri: redirect_uri,
                                  code_verifier: code_verifier }, required: :code)
      verify_nonce!(token_set.id_token, expected_nonce) unless expected_nonce.nil?
      token_set
    end

    def refresh(refresh_token:)
      token_request("refresh", { grant_type: "refresh_token", refresh_token: refresh_token }, required: :refresh_token)
    end

    def client_credentials_token
      token_request("client-credentials", { grant_type: "client_credentials", scope: @config.scopes.join(" ") })
    end

    # TokenProvider contract (for direct use). admin uses a separate caching provider.
    def access_token
      client_credentials_token.access_token
    end

    # A response that arrived but cannot be read is an AuthError — a 200 is judged by `TokenResponse`, any other status
    # by the status check below: success is HTTP 200 alone (the SDK's rule — RFC 7662 §2.2 names no status, its examples
    # and Keycloak answer 200 — another 2xx is an error status too, registry
    # token-success-status-range-divergent; it was `success?`, any 2xx). A 200 whose body names an OAuth `error` (any
    # but null or "" — `TokenResponse.names_error?`) fails like an error status, before `active` is read. Either carries
    # the code (a String only) unless it overlaps the client secret
    # or the token sent — an error status too, as the grants and the provider do (registry
    # oauth-error-code-surface-divergent: it was nil there).
    def introspect(token)
      form = form!("introspection", token: token, client_id: @config.client_id, client_secret: @config.client_secret)
      resp = TokenResponse.decode_token(Http.read_capped(@http, :post, @endpoints.introspection,
                                                         body: form, max_bytes: Http::TOKEN_RESPONSE_MAX_BYTES,
                                                         what: "introspection"), what: "introspection")
      code = OAuthErrorCode.carried(TokenResponse.oauth_error(resp.body), [@config.client_secret, token])
      failed = TokenResponse.names_error?(resp.body) || resp.status != 200
      raise AuthError.new("introspection failed: HTTP #{resp.status}", oauth_error: code) if failed

      IntrospectionResult.from_response(resp.body)
    rescue Error
      raise
    rescue StandardError => e # non-Faraday exceptions too — net-http 0.10's response header validation
      # raises ArgumentError (outside the adapter's list)
      raise TransportError, "introspection transport error: #{RedactedCause.describe(e)}", cause: RedactedCause.new(e)
    end

    # The body is not used, but it is read — only up to `TOKEN_RESPONSE_MAX_BYTES` (past that, TransportError
    # regardless of status). Success is HTTP 204 only (registry logout-2xx-html-false-success, decision 2026-11-12):
    # Keycloak answers a logout with 204, and `success?` (any 2xx) took an intercepted 200 login page for a logout.
    # Every other status — another 2xx, 3xx, 4xx, 5xx — is an AuthError naming the status, and the body never decides,
    # so it is not parsed: a body that claims to be JSON but is not is no longer a TransportError (d1 · d2 · e4 in
    # hostile_token_response_spec).
    def logout(refresh_token:)
      form = form!("logout", client_id: @config.client_id, client_secret: @config.client_secret,
                             refresh_token: refresh_token)
      resp = Http.read_capped(@http, :post, @endpoints.end_session,
                              body: form, max_bytes: Http::TOKEN_RESPONSE_MAX_BYTES, what: "logout")
      raise AuthError, "logout failed: HTTP #{resp.status}" unless resp.status == 204

      nil
    rescue Error
      raise
    rescue StandardError => e # same as introspect (wraps non-Faraday exceptions too)
      raise TransportError, "logout transport error: #{RedactedCause.describe(e)}", cause: RedactedCause.new(e)
    end

    def validate(token)
      @jwt_validator.validate(token)
    end

    # Validates an id_token with exactly the check `exchange_code` runs on the id_token before it compares the nonce —
    # both go through this method. The signature is verified against the realm JWKS through the same key store
    # `validate` uses (one cache, one refetch limit, one backoff), under the `signature_algorithms` pin (an HS
    # algorithm is refused even when allowed — a JWKS holds public keys only) and the 256,000-byte length cap. `iss`
    # must match exactly, `aud` must contain the configured `client_id` (not `expected_audience`, which restricts
    # access tokens), and `exp` is required, checked with the clock skew. Then the token kind: the payload `typ` must
    # be exactly the String `"ID"` — a missing, non-String or other value is refused. Last, the authorized party
    # (OIDC Core §3.1.3.7 steps 4-5): with more than one `aud` an `azp` is required, and an `azp` that is present
    # (JSON null included) must be `client_id`. The nonce is not compared — that stays in `exchange_code`. A failed
    # check raises TokenValidationError, as `validate` does (and TransportError when the JWKS cannot be fetched).
    def validate_id_token(id_token)
      @jwt_validator.validate_id_token(id_token, client_id: @config.client_id)
    end

    private

    # id_token의 nonce 클레임을 대조하기 전에 강화 JwtValidator로 서명·iss·aud·exp·종류(typ "ID")·azp까지 검증한다 —
    # 공개 `validate_id_token` 과 한 길이다(검사를 둘로 나누지 않는다). aud·azp 는 `expected_audience` 재정의가 아니라
    # **client_id** 다(OIDC Core §2·§3.1.3.7) — 재정의는 액세스 토큰의 것. `validate` 가 아니다 — `validate` 는 접근 토큰이
    # 아닌 종류(typ "ID")를 거부한다. 검증기(=키 저장소)는 `validate` 와 같은 하나를 쓴다.
    def verify_nonce!(id_token, expected_nonce)
      raise AuthError, "authorization_code exchange failed: missing id_token for nonce validation" if id_token.nil?

      validated = validate_id_token(id_token)
      return if validated.claims["nonce"] == expected_nonce

      raise AuthError, "authorization_code exchange failed: unexpected nonce"
    rescue TokenValidationError => e
      raise AuthError, "authorization_code exchange failed: invalid id_token: #{e.message}"
    end

    # 토큰 그랜트 하나와 그 오류 경계(§4). 하위 예외는 SDK 타입이 되고 `cause` 에는 원본 대신 `RedactedCause` 가 달린다.
    # ⚠️ OAuth 오류는 **코드와 HTTP 상태만** 싣는다 — `error_description` 은 서버가 고른 자유 문장이라 토큰을
    # 되울릴 수 있고, 오류 본문이 JSON 이 아니면 rack-oauth2 가 본문 전체를 거기 넣는다. 코드 자리도 서버 값이라
    # `OAuthErrorCode.carried` 가 허락한 것만 메시지와 `oauth_error` 에 함께 싣는다(이 요청이 보낸 비밀과 겹치면 뺀다).
    # 싣지 않은 코드의 자리에는 그 응답이 코드를 보냈는가만 적는다 — `error` 가 없거나 비었으면(`missing?` · 객체가 아닌
    # 본문 포함) 「no OAuth error code」, 보냈으나 뺐으면 「non-standard error code」(등록부 auth-error-message-misnames —
    # 코드 없는 503 HTML 도 후자였다).
    # ⚠️ 마지막 `StandardError` 는 형식이 틀린 200 을 읽다 나는 것(NoMethodError·AttrMissing·'Unknown Token Type')과
    # `to_token_set` 의 형 변환 실패다 — 원본이 새면 Ruby 3.2 의 NoMethodError 가 본문을 인용한다.
    # ⚠️ 필수 값(`code`·`refresh_token`)이 비면 보내지 않는다 — rack-oauth2 의 그랜트가 하던 검사이고, 그때는 이 경계
    # 밖에서 raw `AttrRequired::AttrMissing` 으로 샜다.
    def token_request(operation, params, required: nil)
      raise AuthError, "#{operation} failed: #{required} is required" if required && missing?(params[required])

      to_token_set(oauth_token(post_grant(operation, params)))
    rescue Error
      raise
    rescue Rack::OAuth2::Client::Error => e
      error = e.response[:error]
      code = OAuthErrorCode.carried(error, [@config.client_secret, *params.values_at(*SENT_SECRETS)])
      shown = code || (missing?(error) ? "no OAuth error code" : "non-standard error code")
      raise AuthError.new("#{operation} failed: #{shown} (HTTP #{e.status})", oauth_error: code),
            cause: RedactedCause.new(e)
    rescue Faraday::Error => e
      raise TransportError, "token endpoint transport error: #{RedactedCause.describe(e)}", cause: RedactedCause.new(e)
    rescue StandardError => e
      raise AuthError, "#{operation} failed: unusable token response (#{e.class})", cause: RedactedCause.new(e)
    end

    # 그랜트를 SDK 커넥션으로 보낸다 — 클라이언트 인증은 rack-oauth2 의 기본(`:basic`)과 같은 모양(id·secret 을
    # 각각 form-url-encode 한 뒤 base64)이고, 빈 값은 rack-oauth2 의 `Util.compact_hash` 처럼 보내지 않는다.
    # 본문은 `TOKEN_RESPONSE_MAX_BYTES` 까지만 읽는다. 못 읽는 200 은 `TokenResponse` 의 AuthError 이고(`rescue Error`
    # 가 그대로 올린다), 그 밖의 상태(201–299 도)의 못 읽는 본문은 날 바이트로 남아 `oauth_token` 이 상태로 판정한다.
    def post_grant(operation, params)
      form = form!(operation, **params).reject { |_, v| v.nil? || v.to_s.match?(/\A[[:space:]]*\z/) }
      pair = [@config.client_id, @config.client_secret].map { |v| URI.encode_www_form_component(v) }.join(":")
      basic = { "Authorization" => "Basic #{Base64.strict_encode64(pair)}" }
      # 보내다 · 읽다 난 하위 예외는 `TokenResponse.read` 가 TransportError 로 바꾼다(응답이 오지 않았다).
      TokenResponse.decode_token(TokenResponse.read(@http, @endpoints.token, body: form, headers: basic))
    end

    # rack-oauth2 의 응답 규칙(`Client#handle_response` — 2.3.0 client.rb:205-240)을 SDK 가 읽은 본문에 그대로 건다:
    # 성공은 token_type 이 bearer 인 `AccessToken::Bearer`, 그 밖은 `Client::Error`.
    # 그 메서드는 private 이라 규칙만 옮겼다 — 결과·오류는 rack-oauth2 의 공개 타입이라 위 오류 대응이 그대로다.
    # 객체가 아닌 200 본문은 rack-oauth2 처럼 NoMethodError 로 떨어져 `token_request` 가 AuthError 로 바꾼다.
    # ⚠️ 셋은 rack-oauth2 와 다르다(`TokenResponse.granted?`): 성공은 200 하나다 — rack-oauth2 는 201 도 받는다(등록부
    # token-success-status-range-divergent) — 그리고 200 이라도 OAuth `error` 를 실은 본문은 `Client::Error` 다(등록부
    # auth-2xx-error-code-divergent). 어느 쪽이든 오류 상태와 같은 메시지 · 코드이고 실린 토큰은 쓰지 않는다. 그리고 객체가
    # 아닌 오류 본문은 빈 오류다 — rack-oauth2 의 'Unknown' 은 서버가 보낸 코드가 아니고(auth-error-message-misnames), 그것이
    # 함께 싣던 본문은 아무도 읽지 않는다(`token_request` 가 읽는 것은 `error` 뿐이고 원인은 `RedactedCause` 다).
    def oauth_token(resp)
      body = resp.body
      unless TokenResponse.granted?(resp)
        raise Rack::OAuth2::Client::Error.new(resp.status, body.is_a?(Hash) ? body.transform_keys(&:to_sym) : {})
      end

      token_hash = body.transform_keys(&:to_sym)
      raise "Unknown Token Type" unless token_hash[:token_type]&.downcase == "bearer"

      Rack::OAuth2::AccessToken::Bearer.new(token_hash)
    end

    # rack-oauth2 의 `attr_required` 와 같은 「비었다」 — nil 이거나 빈 값(공백뿐인 문자열은 비지 않았다).
    def missing?(value)
      value.respond_to?(:empty?) ? value.empty? : value.nil?
    end

    # 폼 값이 잘못된 UTF-8 이면 요청 없이 거부하고(어느 자리인지만 말한다) 아니면 폼을 돌려준다. Faraday 의 폼
    # 인코더(`Faraday::Utils.escape` 의 `gsub`)가 그것에서 raw ArgumentError 를 냈다(실측: logout·introspect 는 요청 0 건에
    # raw, 그랜트는 「unusable token response (ArgumentError)」라는 틀린 말). 고쳐 쓰지 않는다.
    def form!(operation, **form)
      bad = form.find { |_, v| v.is_a?(String) && !v.valid_encoding? }
      raise AuthError, "#{operation} failed: #{bad.first} is not valid UTF-8" if bad

      form
    end

    def oauth_client(redirect_uri: nil)
      Rack::OAuth2::Client.new(
        identifier: @config.client_id,
        secret: @config.client_secret,
        authorization_endpoint: @endpoints.authorization,
        token_endpoint: @endpoints.token,
        redirect_uri: redirect_uri
      )
    end

    # `expires_in` 은 `TokenSet.from_response` 와 같이 정수로 읽는다(문자열 "300" 허용) — 예전에는 문자열이면
    # `Float + String` 의 TypeError 가 경계를 뚫었다. 변환 실패는 `token_request` 가 AuthError 로 바꾼다.
    def to_token_set(token)
      raw = token.raw_attributes || {}
      expires_in = token.expires_in && Integer(token.expires_in)
      TokenSet.new(
        access_token: token.access_token,
        token_type: "Bearer",
        expires_in: expires_in,
        refresh_token: token.refresh_token,
        id_token: raw[:id_token] || raw["id_token"],
        scope: raw[:scope] || raw["scope"],
        expires_at: expires_in ? Time.now.to_f + expires_in : nil
      )
    end
  end
end
