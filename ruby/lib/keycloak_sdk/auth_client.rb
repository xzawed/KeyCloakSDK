# frozen_string_literal: true

require "securerandom"
require "digest"
require "base64"
require "uri"

module KeycloakSdk
  # Authentication facade. The authorization URL (PKCE) is assembled without a network call, and the three grants ·
  # introspection (RFC7662) · logout are sent on the SDK's Faraday connection, which reads the token response body
  # only up to the cap. No OAuth2 client gem is involved (rack-oauth2 was dropped — it loaded ActiveSupport globally).
  # It implements TokenProvider (for direct use), but admin uses a separate caching ClientCredentialsTokenProvider (§4).
  class AuthClient
    include TokenProvider

    # The shape of an OAuth error code — kept for 1.x (`yard diff`); what is carried is `OAuthErrorCode.carried`'s call.
    OAUTH_CODE = OAuthErrorCode::SHAPE

    # 토큰 엔드포인트가 그랜트를 거절했다 — 상태와 본문의 `error` 만 든다. 경계(`token_request`)가 AuthError 로 바꾸고
    # 원본은 `RedactedCause` 로만 남는다(rack-oauth2 의 `Client::Error` 자리를 대신한다).
    class GrantRefused < StandardError
      attr_reader :status, :error

      def initialize(status, error)
        @status = status
        @error = error
        super("token endpoint refused the grant: HTTP #{status}")
      end
    end

    # 200 이지만 쓸 토큰이 없다 — 메시지가 `unusable token response (…)` 괄호 안의 낱말이다. `access_token` 이 비면
    # 「AttrRequired::AttrMissing」 — 1.x 내내 메시지가 그 낱말이었고(rack-oauth2 의 `AccessToken` 이 내던 클래스 이름 ·
    # `token_response_class_spec` r4) 메시지는 바꾸지 않는다.
    class UnusableTokenResponse < StandardError; end
    private_constant :GrantRefused, :UnusableTokenResponse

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
    # `exchange_code`. `scope` is always `openid` once, first, then the given (or configured) scopes in order.
    #
    # `extra_params` adds parameters to the URL — a Hash of name (String or Symbol) to String: `login_hint`, `prompt`,
    # `kc_idp_hint`, `ui_locales`, `acr_values`, `max_age`, `claims`, `kc_action`, … Each value is percent-encoded and
    # otherwise sent as given ("" as `name=`). ConfigError refuses, before the verifier is generated, a name that is not
    # one or more of `A-Z a-z 0-9 . _ ~ -`, a name the SDK sets itself or that would replace the request, move the
    # answer or leak a secret (`state`, `redirect_uri`, `request`, `response_mode`, `client_secret`, … — `state:`,
    # `nonce:` and `scopes:` have their own keywords), a name given twice, and a value that is not a String with a UTF-8
    # form. Names are compared ignoring case, as Keycloak does. The error never quotes a value.
    #
    # `state` and `nonce` are generated when they are not given (or nil). A given value is sent as its `to_s`, which the
    # returned request carries too; a blank one ("", only whitespace, false) and an Array or Hash raise ConfigError
    # — a blank one used to be left out of the URL, so the login went out without its CSRF or replay check.
    def create_authorization_request(redirect_uri:, scopes: nil, state: nil, nonce: nil, extra_params: nil)
      redirect_uri = RedirectUri.check!(redirect_uri)
      extra = ExtraParams.check!(extra_params)
      state = AuthorizationUrl.one_time_value(:state, state)
      nonce = AuthorizationUrl.one_time_value(:nonce, nonce)
      verifier = SecureRandom.urlsafe_base64(64)
      challenge = Base64.urlsafe_encode64(Digest::SHA256.digest(verifier), padding: false)
      params = {
        scope: AuthorizationUrl.scope(scopes || @config.scopes),
        state: state,
        nonce: nonce,
        code_challenge: challenge,
        code_challenge_method: :S256,
        redirect_uri: redirect_uri,
        response_type: "code",
        client_id: @config.client_id
      }
      url = AuthorizationUrl.build(@endpoints.authorization, params, extra)
      AuthorizationRequest.new(url: url, state: state, code_verifier: verifier, nonce: nonce)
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
      form = form!("introspection", token: token, **TokenResponse.client_form(@config))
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
      form = form!("logout", **TokenResponse.client_form(@config), refresh_token: refresh_token)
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
    # 되울릴 수 있다. 코드 자리도 서버 값이라
    # `OAuthErrorCode.carried` 가 허락한 것만 메시지와 `oauth_error` 에 함께 싣는다(이 요청이 보낸 비밀과 겹치면 뺀다).
    # 싣지 않은 코드의 자리에는 그 응답이 코드를 보냈는가만 적는다 — `error` 가 없거나 비었으면(`missing?` · 객체가 아닌
    # 본문 포함) 「no OAuth error code」, 보냈으나 뺐으면 「non-standard error code」(등록부 auth-error-message-misnames —
    # 코드 없는 503 HTML 도 후자였다).
    # ⚠️ 마지막 `StandardError` 는 형식이 틀린 200 을 읽다 나는 것(NoMethodError·빈 access_token·'Unknown Token Type')과
    # `to_token_set` 의 형 변환 실패다 — 원본이 새면 Ruby 3.2 의 NoMethodError 가 본문을 인용한다.
    # ⚠️ 필수 값(`code`·`refresh_token`)이 비면 보내지 않는다 — 예전 rack-oauth2 의 그랜트가 하던 검사다.
    def token_request(operation, params, required: nil)
      raise AuthError, "#{operation} failed: #{required} is required" if required && missing?(params[required])

      to_token_set(oauth_token(post_grant(operation, params)))
    rescue Error
      raise
    rescue GrantRefused => e
      refused!(operation, params, e)
    rescue Faraday::Error => e
      raise TransportError, "token endpoint transport error: #{RedactedCause.describe(e)}", cause: RedactedCause.new(e)
    rescue StandardError => e
      kind = e.is_a?(UnusableTokenResponse) ? e.message : e.class
      raise AuthError, "#{operation} failed: unusable token response (#{kind})", cause: RedactedCause.new(e)
    end

    def refused!(operation, params, refusal)
      code = OAuthErrorCode.carried(refusal.error, [@config.client_secret,
                                                    *params.values_at(*OAuthErrorCode::GRANT_SECRETS)])
      shown = code || (missing?(refusal.error) ? "no OAuth error code" : "non-standard error code")
      raise AuthError.new("#{operation} failed: #{shown} (HTTP #{refusal.status})", oauth_error: code),
            cause: RedactedCause.new(refusal)
    end

    # 그랜트를 SDK 커넥션으로 보낸다 — 클라이언트 인증은 `TokenResponse.client_auth`(시크릿이 있으면 HTTP Basic, 없으면
    # 본문의 `client_id`)이고, 빈 값(nil · 공백뿐인 문자열)은 보내지 않는다.
    # 본문은 `TOKEN_RESPONSE_MAX_BYTES` 까지만 읽는다. 못 읽는 200 은 `TokenResponse` 의 AuthError 이고(`rescue Error`
    # 가 그대로 올린다), 그 밖의 상태(201–299 도)의 못 읽는 본문은 날 바이트로 남아 `oauth_token` 이 상태로 판정한다.
    def post_grant(operation, params)
      headers, client = TokenResponse.client_auth(@config)
      form = TokenResponse.sendable_form(form!(operation, **params, **client))
      # 보내다 · 읽다 난 하위 예외는 `TokenResponse.read` 가 TransportError 로 바꾼다(응답이 오지 않았다).
      TokenResponse.decode_token(TokenResponse.read(@http, @endpoints.token, body: form, headers: headers))
    end

    # 그랜트 응답의 판정 — 성공은 200 하나이고(`TokenResponse.granted?` · 등록부 token-success-status-range-divergent),
    # 200 이라도 OAuth `error` 를 실은 본문은 거절이다(등록부 auth-2xx-error-code-divergent). 거절은 `GrantRefused` 이고
    # 어느 쪽이든 오류 상태와 같은 메시지 · 코드이며 실린 토큰은 쓰지 않는다. 객체가 아닌 오류 본문은 코드 없는 거절이다
    # (auth-error-message-misnames). 성공은 token_type 이 bearer(대소문자 무시)이고 access_token 이 빈 값이 아닌 응답의
    # 키를 심볼로 바꾼 Hash 다. 객체가 아닌 200 본문은 NoMethodError 로 떨어져 `token_request` 가 AuthError 로 바꾼다.
    def oauth_token(resp)
      body = resp.body
      raise GrantRefused.new(resp.status, body.is_a?(Hash) ? body["error"] : nil) unless TokenResponse.granted?(resp)

      token_hash = body.transform_keys(&:to_sym)
      raise "Unknown Token Type" unless token_hash[:token_type]&.downcase == "bearer"
      raise UnusableTokenResponse, "AttrRequired::AttrMissing" if missing?(token_hash[:access_token])

      token_hash
    end

    # 「비었다」 — nil 이거나 빈 값(공백뿐인 문자열은 비지 않았다).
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

    # `expires_in` 은 `TokenSet.from_response` 와 같이 정수로 읽는다(문자열 "300" 허용) — 예전에는 문자열이면
    # `Float + String` 의 TypeError 가 경계를 뚫었다. 변환 실패는 `token_request` 가 AuthError 로 바꾼다.
    def to_token_set(token)
      expires_in = token[:expires_in] && Integer(token[:expires_in])
      TokenSet.new(
        access_token: token[:access_token],
        token_type: "Bearer",
        expires_in: expires_in,
        refresh_token: token[:refresh_token],
        id_token: token[:id_token],
        scope: token[:scope],
        expires_at: expires_in ? Time.now.to_f + expires_in : nil
      )
    end
  end
end
