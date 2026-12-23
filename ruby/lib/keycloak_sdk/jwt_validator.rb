# frozen_string_literal: true

require "jwt"

module KeycloakSdk
  # The signature algorithms `Config` accepts in `signature_algorithms` — the JWS `alg` names, in their canonical
  # spelling, this validator verifies with a public JWK (`Config` matches them ignoring ASCII case and stores this
  # spelling, because ruby-jwt compares case-insensitively and a lowercase pin works today; the other eight SDKs compare
  # exact case, where a lowercase name never validated a token). It is ruby-jwt 3.x's signing registry
  # (`JWT::JWA.find(name).alg`) without `none` and HS256/384/512 (the keys come only from the realm JWKS — a public
  # document), each measured end to end
  # (jwt_validator_spec: a token signed with it validates under it alone). ruby-jwt has no EdDSA and no OKP JWK
  # without the `jwt-eddsa` gem, so EdDSA is not here. Anything else used to construct and then fail every token.
  SIGNATURE_ALGORITHMS = %w[RS256 RS384 RS512 PS256 PS384 PS512 ES256 ES384 ES512 ES256K].freeze
  private_constant :SIGNATURE_ALGORITHMS

  # Self-hardened JWT validator. It overrides every unsafe ruby-jwt default:
  # RS256 pin (none/confusion rejected structurally) · exact iss · aud membership · exp required · nbf · clock skew.
  # Keys are looked up through the DoS-safe JwksStore (a forged signature triggers no refetch). The header alg is
  # not used to choose the verification algorithm. `validate` takes access tokens only (token type); an id_token goes
  # through `validate_id_token` (token type `ID` · authorized party).
  class JwtValidator
    # 받는 토큰의 길이 상한(아홉 언어 공통). Microsoft.IdentityModel 의 `DefaultMaximumTokenSizeInBytes` 와 같은 수이고,
    # Keycloak 26.6 기본값이 받는 가장 긴 Bearer(65,459 B)의 약 3.9 배라 서버가 낸 토큰은 거부하지 않는다.
    JWT_MAX_BYTES = 256_000
    private_constant :JWT_MAX_BYTES

    # 접근 토큰의 페이로드 `typ`(org.keycloak.util.TokenUtil 의 TOKEN_TYPE_BEARER · TOKEN_TYPE_DPOP) — 접근 토큰 경로는
    # 이 둘만 받는다(허용 목록, ASCII 대소문자 무시 — Keycloak 자신의 TokenVerifier.TokenTypeCheck 가 equalsIgnoreCase 다).
    ACCESS_TOKEN_TYPES = %w[Bearer DPoP].freeze
    private_constant :ACCESS_TOKEN_TYPES

    # 접근 토큰이 아닌 Keycloak 토큰의 페이로드 `typ` — id_token · refresh · offline · 백채널 logout · 직렬화된 id_token.
    # 허용 목록 밖이라 거부되고, 대소문자까지 정확히 이 다섯 중 하나일 때만 거부 문구가 그 값을 말한다.
    NOT_ACCESS_TOKEN_TYPES = %w[ID Refresh Offline Logout Serialized-ID].freeze
    private_constant :NOT_ACCESS_TOKEN_TYPES

    # id_token 경로가 받는 유일한 페이로드 `typ` — 접근 토큰 경로처럼 **허용 목록**이다. Keycloak 26.6.9 는
    # id_token 을 한 곳(`TokenManager.AccessTokenResponseBuilder.generateIDToken`)에서만 만들고 거기서 늘 "ID" 를 싣는다
    # (실서버 통합 시험도 "ID" 를 쟀다). 그래서 부재 · 문자열이 아닌 값 · 그 밖의 문자열은 전부 거부다 — aud 에 client_id 가
    # 있고 azp 가 client_id 인 접근 토큰(typ "Bearer", 소문자 "bearer" 도)이 id_token 검사를 지나던 틈을 닫는다.
    ID_TOKEN_TYPE = "ID"
    private_constant :ID_TOKEN_TYPE

    # ⚠️ Do not write the `clock_skew` default here as a number — `Config` is its single definition site (the same
    # class of issue as Task D1). This class is public too, so a consumer can construct it directly, and if the two
    # sites diverge, expired tokens pass for longer on that path only.
    def initialize(issuer:, audience:, jwks_store:, algorithms: ["RS256"], clock_skew: Config::DEFAULT_CLOCK_SKEW)
      # ruby-jwt's verify_iss/verify_aud builders silently become no-ops when the value is nil, so the checks are
      # skipped even with verify_iss:true/verify_aud:true turned on — guarded fail-closed.
      raise ConfigError, "issuer is required" if issuer.nil? || issuer.to_s.strip.empty?
      raise ConfigError, "audience is required" if audience.nil? || audience.to_s.strip.empty?

      @issuer = issuer
      @audience = audience
      @jwks_store = jwks_store
      @algorithms = algorithms
      @clock_skew = clock_skew
      @parsed_key_set = nil # [key set, JWT::JWK::Set] — see parsed_key_set
    end

    # The expected aud is config.expected_audience (when set) — when unset, client_id as before.
    def self.from_config(config:, jwks_store:)
      new(issuer: OidcEndpoints.from_config(config).issuer,
          audience: config.expected_audience || config.client_id, jwks_store: jwks_store,
          algorithms: config.signature_algorithms, clock_skew: config.clock_skew)
    end

    # Validates an access token. `audience:` is the expected aud for this call only (default = the value given at
    # construction). After every other check passes, the token kind is an allow-list, as in Keycloak's own
    # resource-side check: the payload `typ` must be a String equal to `Bearer` or `DPoP`, ignoring ASCII case. A
    # missing, non-String or other `typ` is refused — another kind of Keycloak token (`ID`, `Refresh`, `Offline`,
    # `Logout`, `Serialized-ID`, whose message names it) or a realm-signed JWT without `typ` (a JARM authorization
    # response, whose message is constant). An id_token goes through `validate_id_token`.
    # ⚠️ nil or blank is a ConfigError, as in the constructor — with `aud: nil`, ruby-jwt skips the aud check.
    def validate(token, audience: @audience)
      validated = verify(token, audience)
      require_access_token_type!(validated.claims)
      validated
    end

    # Validates an id_token — the check the code exchange runs before it compares the nonce, and the one
    # `AuthClient#validate_id_token` exposes: every check of `validate` with aud held to `client_id` — not to the
    # configured audience, which restricts access tokens. Then the token kind, an allow-list: the payload `typ` must be
    # exactly the String `"ID"` (Keycloak types its id_tokens so); a missing, non-String or other value is refused
    # with a constant message. Then the authorized party (OIDC Core §3.1.3.7 steps 4-5): an id_token with more than one
    # audience must carry `azp`, and an `azp` that is present must be `client_id`. The key store (cache · refetch
    # limit · backoff) is this instance's single one. ⚠️ nil or blank `client_id` is a ConfigError.
    def validate_id_token(token, client_id:)
      raise ConfigError, "client_id is required" if client_id.nil? || client_id.to_s.strip.empty?

      validated = verify(token, client_id)
      require_id_token_type!(validated.claims) # the kind comes before azp — being an id_token is azp's premise
      require_authorized_party!(validated.claims, client_id)
      validated
    end

    private

    # 두 진입점이 나누는 검증 본문 — 기대 aud 만 다르다.
    def verify(token, audience)
      refetch = { refused: false } # the key loader marks a forced refetch the store refused (rate limit)
      reject_oversized!(token) # ⚠️ it comes first — before splitting · decoding · the JWKS load (method below)
      raise ConfigError, "audience is required" if audience.nil? || audience.to_s.strip.empty?
      # ⚠️ ruby-jwt `split`s the token first of all, and with invalid UTF-8 that is a raw ArgumentError (measured).
      if token.is_a?(String) && !token.valid_encoding?
        raise TokenValidationError, "JWT validation failed: token is not valid UTF-8"
      end

      reject_symmetric!(token) # ⚠️ before `JWT.decode` — the alg pin and the key lookup are both inside it
      reject_kidless!(token) # the same place, the same reason
      reject_critical!(token)

      payload, = JWT.decode(token, nil, true, decode_options(audience, refetch))
      to_validated(payload)
    rescue JWT::DecodeError => e
      # ⚠️ ruby-jwt's messages DO quote the input — kid, iss, aud, CR/LF and all (measured on jwt 3.4) — and their
      # cause does too (a segment that is not JSON: the JSON::ParserError carries the decoded segment). So neither is
      # carried: the text comes from `JwtRefusal` and the chain is cut with `RedactedCause` (TokenValueEcho spec).
      raise TokenValidationError, "JWT validation failed: #{JwtRefusal.text(e, audience, refetch[:refused])}",
            cause: RedactedCause.new(e)
    end

    # 토큰 종류 — 접근 토큰 경로만. 허용 목록이다: String 이고 ASCII 대소문자를 무시하고 Bearer 나 DPoP 와 같을 때만
    # 지난다(`casecmp` 는 A–Z 만 접는다 — 유니코드 접기인 `casecmp?` 가 아니다). 부재 · String 이 아닌 값 · 그 밖의 문자열은
    # 거부다 — typ 이 없는 realm 서명 JWT(JARM 인가 응답, aud = client_id)가 접근 토큰으로 받아들여졌다. 정확히 다섯 종류면
    # 그 값을 인용하고(다섯 상수 중 하나다), 나머지는 상수 문구다 — 토큰이 고른 typ 을 인용하지 않는다.
    def require_access_token_type!(claims)
      typ = claims["typ"]
      if typ.is_a?(String)
        return if ACCESS_TOKEN_TYPES.any? { |t| typ.casecmp(t)&.zero? }
        if NOT_ACCESS_TOKEN_TYPES.include?(typ)
          raise TokenValidationError, "JWT validation failed: not an access token (typ \"#{typ}\")"
        end
      end
      raise TokenValidationError, "JWT validation failed: not an access token (typ is not Bearer or DPoP)"
    end

    # 토큰 종류 — id_token 경로만. 허용 목록이다: String 이고 대소문자까지 "ID" 와 같을 때만 지난다. 값을 인용하지 않는다 —
    # 토큰이 고른 문자열이다(azp 를 인용하지 않는 것과 같은 이유).
    def require_id_token_type!(claims)
      typ = claims["typ"]
      return if typ.is_a?(String) && typ == ID_TOKEN_TYPE

      raise TokenValidationError, "JWT validation failed: not an id_token (typ is not \"ID\")"
    end

    # 권한 부여 당사자 — id_token 경로만. 접근 토큰의 azp 는 그것을 요청한 클라이언트라 aud 와 다른 것이 정상이다.
    # azp 는 있으면(JSON null 도 있는 것이다) 문자열이고 client_id 와 같아야 한다.
    def require_authorized_party!(claims, client_id)
      if claims.key?("azp")
        return if claims["azp"].is_a?(String) && claims["azp"] == client_id

        raise TokenValidationError, "JWT validation failed: azp does not match the client id"
      end
      return unless claims["aud"].is_a?(Array) && claims["aud"].length > 1

      raise TokenValidationError, "JWT validation failed: azp is required when aud has more than one value"
    end

    # 길이 상한 — ruby-jwt 는 서명을 보기 전에 토큰을 나누고 base64·JSON 디코드하며(할당이 길이에 비례한다), 키는
    # 그 뒤에 JWKS 에서 찾는다. 단위는 `bytesize`(진짜 JWT 는 ASCII 라 문자 수와 같다)이고, 잘못된 UTF-8 이어도 잴 수
    # 있어 `validate` 의 인코딩 검사보다 앞이다. String 이 아닌 값은 지금처럼 ruby-jwt 가 거부한다.
    def reject_oversized!(token)
      return unless token.is_a?(String) && token.bytesize > JWT_MAX_BYTES

      raise TokenValidationError, "JWT validation failed: token exceeds #{JWT_MAX_BYTES} bytes"
    end

    # ⚠️ 허용 목록에 든 HS(대칭) 알고리즘은 kid · 키 조회 · JWKS 요청 **전에** 거부한다(등록부 hs-refusal-rests-on-libraries)
    # — 검증 키는 realm JWKS(공개 문서)에서만 오므로 HMAC 비밀이 될 수 있는 것은 공개된 값뿐이다. 설정 핀은 ruby-jwt 가
    # `JWT.decode` 안에서, 키를 찾는 그 호출 안에서 걸므로 헤더 alg 를 여기서 직접 본다. 허용 여부는 ruby-jwt 와 같이
    # 대소문자 없이 견준다(`valid_alg?` 의 `casecmp` — 아니면 `hs256` 이 핀을 지나 키를 찾았다, 실측). 허용 목록 밖의
    # alg 와 읽을 수 없는 헤더는 판정하지 않는다 — 지금처럼 ruby-jwt 가 거부한다.
    def reject_symmetric!(token)
      alg = header(token)["alg"]
      return unless alg.is_a?(String) && alg.upcase.start_with?("HS")
      return unless allowed_alg?(alg)

      raise TokenValidationError, "JWT validation failed: algorithm not allowed: #{alg} (a JWKS holds public keys only)"
    end

    # 비지 않은 문자열 `kid` 가 없는 헤더는 JWKS 요청 전에 모르는 kid 로 거부한다(등록부 kid-missing-divergent) — Keycloak 은
    # 모든 토큰에 kid 를 쓰고, 재조회는 헤더에 kid 를 더하지 못한다. ruby-jwt 도 거부했지만(x5t 만 있어도 — 실측) 제 문구
    # (`No key id (kid) or x5t …` · `Invalid type for kid …`)였다 — 아홉 언어가 모르는 kid 의 거부로 맞춘다. 핀 밖 alg 와
    # 읽을 수 없는 헤더는 지금처럼 ruby-jwt 가 거부한다.
    def reject_kidless!(token)
      head = header(token)
      return unless head["alg"].is_a?(String) && allowed_alg?(head["alg"])
      return if head["kid"].is_a?(String) && !head["kid"].empty?

      raise TokenValidationError, "JWT validation failed: unknown kid"
    end

    # `crit` 는 검증기가 알아야 하는 헤더 매개변수를 부른다(RFC 7515 §4.1.11) — 이 SDK 가 아는 것은 없으므로 값과 무관하게
    # JWKS 요청 전에 거부한다. ruby-jwt 는 보지 않는다. 토큰이 고른 이름은 싣지 않는다.
    def reject_critical!(token)
      return unless header(token).key?("crit")

      raise TokenValidationError, "JWT validation failed: critical header parameters are not supported"
    end

    # ruby-jwt 의 `valid_alg?` 처럼 대소문자 없이 견준다.
    def allowed_alg?(alg) = Array(@algorithms).any? { |a| a.to_s.casecmp(alg)&.zero? }

    # 헤더 — ruby-jwt 가 `JWT.decode` 에서 읽는 그 해석(`JWT::EncodedToken#header`)으로 읽는다. 못 읽으면 빈 Hash.
    def header(token)
      head = JWT::EncodedToken.new(token).header
      head.is_a?(Hash) ? head : {}
    rescue StandardError # 기형 헤더 · String 이 아닌 값 — 판정은 지금의 길(ruby-jwt)에 맡긴다
      {}
    end

    def decode_options(audience, refetch)
      {
        algorithms: @algorithms,
        jwks: jwks_loader(refetch),
        verify_iss: true, iss: @issuer,
        verify_aud: true, aud: audience,
        verify_expiration: true,
        verify_not_before: true,
        required_claims: %w[exp iss aud],
        leeway: @clock_skew
      }
    end

    # 초기 호출 {kid:}=캐시, 미해결 시 {kid_not_found:true, invalidate:true, kid:}=재조회.
    # JwksStore#key_set(force:)는 cold-cache 재조회가 rate-limit되면 nil을 반환할 수 있으므로
    # 빈 key set으로 폴백한다 — ruby-jwt에 nil을 넘기면 raw NoMethodError가 나므로 반드시 가드한다.
    #
    # A forced call the store refused (its 30-second window) hands back the very set the first call did — `JwksStore`
    # returns its cache object as is, and a refetch replaces it with a new one — so the same object marks the refusal
    # in `refetch` (the refusal text only: it decides nothing).
    def jwks_loader(refetch)
      previous = nil
      lambda do |opts|
        force = opts[:kid_not_found] || opts[:invalidate] || false
        set = @jwks_store.key_set(force: force)
        refetch[:refused] = force && set.equal?(previous)
        previous = set
        set ? parsed_key_set(set) : { "keys" => [] }
      end
    end

    # 읽은 키셋 — 받은 집합이 지난번과 **같은 객체**면 그때 만든 `JWT::JWK::Set` 을 준다. ⚠️ Hash 를 넘기면 ruby-jwt 가
    # 검증마다 키를 전부 다시 읽었다(RSA 하나 ≈ 54 µs 실측 · 서명 검증보다 크다 — 등록부 audit-1218-reparse). `JwksStore` 는
    # 적재마다 새 객체로 바꾸므로 회전 · 재조회 뒤에는 다시 읽는다. ruby-jwt 는 넘긴 Set 을 `dup` 해 키 객체만 함께 쓴다
    # (키는 읽은 OpenSSL 키를 저장해 둔다 — 여러 스레드가 동시에 처음 읽어도 같은 키를 두 번 만들 뿐이다).
    def parsed_key_set(set)
      memo = @parsed_key_set
      return memo[1] if memo && memo[0].equal?(set)

      parsed = JWT::JWK::Set.new(set)
      @parsed_key_set = [set, parsed]
      parsed
    end

    def to_validated(payload)
      ValidatedToken.new(
        subject: payload["sub"],
        audience: Array(payload["aud"]),
        issuer: payload["iss"],
        expires_at: payload["exp"],
        issued_at: payload["iat"],
        claims: payload
      )
    end
  end
end
