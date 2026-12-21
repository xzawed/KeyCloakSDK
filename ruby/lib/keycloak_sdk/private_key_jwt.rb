# frozen_string_literal: true

require "jwt"
require "openssl"
require "securerandom"

module KeycloakSdk
  # `private_key_jwt` client authentication (RFC 7523 §2.2, OIDC Core §9) — pass an instance as
  # `Config.new(client_authentication:)`. Every request that identifies the client (the three grants, introspection,
  # logout, the token provider and the admin self-grant) then carries a freshly signed client assertion in the form
  # fields `client_assertion_type` and `client_assertion`, and sends no `Authorization` header and no `client_secret`
  # (setting `client_secret` too is a ConfigError).
  #
  # The key is an **unencrypted PKCS#8 PEM** private key (`-----BEGIN PRIVATE KEY-----`); it is parsed once, here, and
  # only the parsed key is kept. `algorithm` is one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384
  # (RS*/PS* need an RSA key of at least 2048 bits, ES256/ES384 an EC key on P-256/P-384). `key_id`, when
  # given, is sent as the JWS `kid` header. `inspect`, `to_s` and `pretty_inspect` show only the method, the algorithm
  # and the key id, and `Marshal.dump` refuses the instance.
  class PrivateKeyJwt
    # ES512 is not offered in any of the nine SDKs (one of them cannot sign P-521 without a new dependency).
    ALGORITHMS = %w[RS256 RS384 RS512 PS256 PS384 PS512 ES256 ES384].freeze
    # ES* → the OpenSSL curve name the key must be on.
    CURVES = { "ES256" => "prime256v1", "ES384" => "secp384r1" }.freeze
    # After trimming surrounding whitespace, exactly one PKCS#8 block and nothing else — the body alphabet has no `-`
    # or `:`, so a second block, text before or after it, a PEM header line (`Proc-Type:`) or another label cannot hide
    # inside it. Matched on the bytes (an invalid encoding cannot raise).
    PKCS8_PEM = %r{\A\s*-----BEGIN PRIVATE KEY-----\r?\n[A-Za-z0-9+/=\r\n]+-----END PRIVATE KEY-----\s*\z}n
    ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
    LIFETIME = 60
    PEM_ERROR = "private_key_jwt key must be an unencrypted PKCS#8 PEM private key " \
                "(convert with: openssl pkcs8 -topk8 -nocrypt)"
    SIGN_ERROR = "private_key_jwt client assertion could not be signed"
    private_constant :ALGORITHMS, :CURVES, :PKCS8_PEM, :ASSERTION_TYPE, :LIFETIME, :PEM_ERROR, :SIGN_ERROR

    # @return [String] the JWS algorithm of the client assertion
    attr_reader :algorithm
    # @return [String, nil] the JWS `kid` header, or nil for none
    attr_reader :key_id

    # Validated in this order — a value that breaks several rules gets the first rule's error (a ConfigError that
    # quotes no part of the key): the algorithm, the PEM form, the key type against the algorithm, the RSA size, an
    # empty key_id.
    def initialize(private_key_pem:, algorithm: "RS256", key_id: nil)
      unless algorithm.is_a?(String) && ALGORITHMS.include?(algorithm)
        raise ConfigError, "private_key_jwt algorithm must be one of #{ALGORITHMS.join(', ')}"
      end

      @algorithm = algorithm.dup.freeze
      @key = parsed_key(private_key_pem)
      check_key!
      @key_id = checked_key_id(key_id)
      freeze
    end

    def inspect
      "#<KeycloakSdk::PrivateKeyJwt method=private_key_jwt algorithm=#{@algorithm.inspect} key_id=#{@key_id.inspect}>"
    end
    alias to_s inspect

    private

    # Marshal 은 비공개 `marshal_dump` 도 부른다 — 그래서 키(OpenSSL::PKey 는 마샬된다 — 실측 1217 바이트)가 덤프로 새지
    # 않는다. 이것을 쥔 Config 의 덤프도 여기서 실패한다.
    def marshal_dump
      raise TypeError, "KeycloakSdk::PrivateKeyJwt cannot be marshalled"
    end

    # 규칙 2 — 꼬리표가 정확히 `PRIVATE KEY` 인 블록 하나일 때만 읽는다(PKCS#1 · SEC1 · 암호화 PKCS#8 · 공개 키 · 인증서는
    # 여기서 끝난다). `PKey.read` 에 빈 암호를 넘긴다 — 암호를 주지 않으면 암호화된 본문에서 터미널 프롬프트로 막힐 수
    # 있다. 해석 오류의 메시지 · 원인은 싣지 않는다(`cause: nil`).
    def parsed_key(pem)
      raise ConfigError, PEM_ERROR, cause: nil unless pem.is_a?(String) && pem.b.match?(PKCS8_PEM)

      begin
        # 다듬어 넘긴다 — 앞 공백(" \n\t")이 있으면 openssl 3 의 디코더가 유효한 블록도 읽지 못했다(실측).
        OpenSSL::PKey.read(pem.b.strip, "")
      rescue OpenSSL::PKey::PKeyError, ArgumentError
        raise ConfigError, PEM_ERROR, cause: nil
      end
    end

    # 규칙 3 · 4 — RS*/PS* 는 RSA(2048 비트 이상), ES* 는 그 곡선의 EC. 다른 계열의 PKCS#8 키(Ed25519 · X25519 · DSA ·
    # RSASSA-PSS 전용 — openssl 이 `PKey::PKey` · `DSA` 로 읽는다)는 규칙 3 이다.
    def check_key!
      curve = CURVES[@algorithm]
      matches = curve ? @key.is_a?(OpenSSL::PKey::EC) && @key.group.curve_name == curve : @key.is_a?(OpenSSL::PKey::RSA)
      raise ConfigError, "private_key_jwt key does not match algorithm #{@algorithm}" unless matches
      return if curve || @key.n.num_bits >= 2048

      raise ConfigError, "private_key_jwt RSA key must be at least 2048 bits"
    end

    # 규칙 5 — 준 key_id 는 비지 않은 문자열이다.
    def checked_key_id(key_id)
      return nil if key_id.nil?
      raise ConfigError, "private_key_jwt key_id must be a String" unless key_id.is_a?(String)
      raise ConfigError, "private_key_jwt key_id must not be empty" if key_id.empty?

      key_id.dup.freeze
    end

    # 요청 하나의 폼 필드 — 매번 새로 서명한다(캐시 · 재사용 없음). 클레임은 정확히 iss · sub(= client_id) · aud(= SDK 의
    # issuer 문자열 하나 — 검증기가 `iss` 로 기대하는 값) · jti(UUIDv4, 122 비트) · iat(벽시계 정수 초) · exp(= iat + 60)이고,
    # 머리는 alg 와 key_id 가 있을 때의 kid 뿐이다(ruby-jwt 3.4 의 `JWT.encode` 는 클레임도 typ 도 더하지 않는다 —
    # private_key_jwt_spec 이 클레임 이름 집합과 머리를 고정한다). `TokenResponse.client_form` 이 `__send__` 로 부른다 —
    # 서명하는 공개 메서드를 늘리지 않는다.
    def form_fields(client_id, audience)
      now = Time.now.to_i
      claims = { "iss" => client_id, "sub" => client_id, "aud" => audience, "jti" => SecureRandom.uuid,
                 "iat" => now, "exp" => now + LIFETIME }
      header = @key_id.nil? ? {} : { "kid" => @key_id }
      { client_assertion_type: ASSERTION_TYPE, client_assertion: sign(claims, header) }
    end

    # 검사를 지난 키로는 실패하지 않는다 — 그래도 실패하면 하위 오류(키를 실을 수 있다)를 버린 AuthError 다.
    def sign(claims, header)
      JWT.encode(claims, @key, @algorithm, header)
    rescue StandardError
      raise AuthError, SIGN_ERROR, cause: nil
    end
  end
end
