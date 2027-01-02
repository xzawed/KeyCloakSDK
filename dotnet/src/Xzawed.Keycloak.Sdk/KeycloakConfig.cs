using System.Security.Cryptography.X509Certificates;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace Xzawed.Keycloak;

/// <summary>Immutable SDK configuration. Build with an object initializer, then pass to
/// <c>KeycloakClient.Create</c> which validates and normalizes it.</summary>
[JsonConverter(typeof(KeycloakConfigJsonConverter))]   // masks clientSecret in ToString() and System.Text.Json serialization.
                                                       // NOTE: reflection-based destructuring loggers (Serilog {@}) read raw
                                                       // properties and bypass this — do not @-destructure KeycloakConfig.
public sealed record KeycloakConfig
{
    public required string ServerUrl { get; init; }

    /// <summary>The public URL browsers use and that Keycloak writes in the token <c>iss</c> (its hostname, or the realm's
    /// Frontend URL) when it differs from <see cref="ServerUrl"/>, which the SDK itself calls. When set, the expected issuer
    /// and the authorization URL come from it, while token, introspection, logout, JWKS and admin requests still go to
    /// <see cref="ServerUrl"/>. Unset (<c>null</c>) or exactly <c>""</c> means <see cref="ServerUrl"/>. Validated and
    /// canonicalised like <see cref="ServerUrl"/> by <see cref="Normalized"/> (<c>FrontendUrl must be an absolute http(s)
    /// URL: &lt;reason&gt;</c>).</summary>
    public string? FrontendUrl { get; init; }

    public required string Realm { get; init; }
    public required string ClientId { get; init; }
    public string? ClientSecret { get; init; }
    public IReadOnlyList<string> Scopes { get; init; } = Array.Empty<string>();

    /// <summary>Value the token's <c>aud</c> must contain (default: <see cref="ClientId"/>). A stock realm
    /// does not put the client id in a client-credentials token's <c>aud</c> — set the resource/audience your
    /// realm actually issues, or add an audience mapper to the client in Keycloak. It governs access-token
    /// validation only: the id_token checked by <c>ExchangeCodeAsync</c> must contain <see cref="ClientId"/>
    /// (OIDC Core §3.1.3.7).</summary>
    public string? ExpectedAudience { get; init; }

    /// <summary>JWT signature algorithms accepted during validation (default ["RS256"]). Set for
    /// ES256/PS256-signed realms — a hardcoded RS256 would reject every otherwise-valid token there. Each must be a JWS name
    /// the validator verifies with a public key, exact case (RS/PS/ES 256–512, plus ML-DSA-44/65/87 where the platform has ML-DSA); <see cref="Normalized"/>
    /// refuses any other (<c>unsupported signature algorithm: &lt;name&gt;</c>).</summary>
    public IReadOnlyList<string> SignatureAlgorithms { get; init; } = new[] { "RS256" };
    internal const int DefaultReadTimeoutMs = 30_000;
    public int ConnectTimeoutMs { get; init; } = 10_000;
    public int ReadTimeoutMs { get; init; } = DefaultReadTimeoutMs;
    public int ClockSkewSeconds { get; init; } = 30;

    /// <summary>The minimum interval, in seconds, between the JWKS refetches a validation asks for — a token whose key id the
    /// cached key set lacks, or (.NET only) a bad signature (default 30, the same in all nine SDKs). It is passed to
    /// <see cref="JwtValidatorOptions.RefreshIntervalSeconds"/>. Must be &gt; 0: <c>Microsoft.IdentityModel</c> takes no
    /// interval under one second, so unlike some of the other SDKs an explicit 0 (no limit) cannot be expressed.</summary>
    public int JwksMinRefetchSeconds { get; init; } = 30;

    /// <summary>Trust anchors for every HTTPS request the SDK sends (token, introspection, logout, JWKS, admin and the admin
    /// token grant). When set they <b>replace</b> the platform trust store: only certificates chaining to one of these roots
    /// are accepted (<see cref="X509ChainTrustMode.CustomRootTrust"/>). Certificate and hostname verification stay on, and
    /// revocation checking keeps the handler's default (<see cref="System.Net.Security.SslClientAuthenticationOptions.CertificateRevocationCheckMode"/>).
    /// Unset (<c>null</c>) keeps the platform trust; an empty collection is refused (<c>TrustedRootCertificates is empty</c>) —
    /// it would make every request fail.</summary>
    public X509Certificate2Collection? TrustedRootCertificates { get; init; }

    /// <summary>Client certificates (mTLS) presented on every HTTPS request the SDK sends. Each must carry its private key
    /// (<c>ClientCertificates[&lt;i&gt;] has no private key</c> otherwise); an empty collection is refused
    /// (<c>ClientCertificates is empty</c>). Unset (<c>null</c>) sends no client certificate.
    /// <para>On Windows, SChannel may refuse a certificate whose key is ephemeral (as <see cref="X509Certificate2.CreateFromPem(ReadOnlySpan{char}, ReadOnlySpan{char})"/>
    /// makes); loading it from PKCS#12 gives it a persisted key.</para></summary>
    public X509Certificate2Collection? ClientCertificates { get; init; }

    /// <summary>How the client authenticates when not with <see cref="ClientSecret"/> — see <see cref="Xzawed.Keycloak.ClientAuthentication"/>.
    /// Unset (<c>null</c>) is today's behaviour. <see cref="Xzawed.Keycloak.ClientAuthentication.TlsClientAuth"/> and
    /// <see cref="Xzawed.Keycloak.ClientAuthentication.PrivateKeyJwt"/> refuse a <see cref="ClientSecret"/> (any non-null value,
    /// <c>""</c> included).</summary>
    public ClientAuthentication? ClientAuthentication { get; init; }

    /// <summary>Validates required fields, ServerUrl and FrontendUrl (when set), and returns a normalized copy
    /// (both URLs canonical, trailing '/' stripped; a FrontendUrl of exactly "" becomes null).</summary>
    public KeycloakConfig Normalized() => NormalizedCore(requireClientId: true);

    /// <summary>The same checks and copy as <see cref="Normalized"/> for the injected admin path
    /// (<c>AdminClient.CreateAsync</c>), minus ClientId: nothing on that path reads it — the injected token provider
    /// authenticates.</summary>
    internal KeycloakConfig NormalizedForAdmin() => NormalizedCore(requireClientId: false);

    /// <summary>The rule for a realm name an application configures: <see cref="Realm"/> and
    /// <c>AdminClient.ForRealm</c>.</summary>
    internal static void RequireRealm(string realm)
    {
        Require(realm, nameof(Realm));
        // 점 조각은 경로 조립 시 realm 을 접어 없앤다(/admin/users/u1). 정확히 "." / ".." 만 거부 — 서수 비교.
        if (realm is "." or "..")
            throw new KeycloakConfigException($"{nameof(Realm)} cannot be \".\" or \"..\"");
        // 짝 없는 서로게이트는 UTF-8 이 없다 — Encoding.UTF8 은 U+FFFD 로 바꿔 다른 realm 의 이름을 내보냈다.
        if (!AdminPathSegment.IsEncodable(realm))
            throw new KeycloakConfigException($"{nameof(Realm)} has no valid UTF-8 encoding");
    }

    private KeycloakConfig NormalizedCore(bool requireClientId)
    {
        Require(ServerUrl, nameof(ServerUrl));
        RequireRealm(Realm);
        if (requireClientId)
            Require(ClientId, nameof(ClientId));
        // tls_client_auth 는 인증서로, private_key_jwt 는 서명한 assertion 으로 인증한다 — 시크릿을 함께 두면 어느 쪽을 보낼지
        // 모호하다. 값은 싣지 않는다. "" 도 설정이다(보내면 Basic `id:` · `client_secret=` 이 되어 그 모양이 바로 거부 대상이다).
        if (ClientAuthentication is not null && ClientSecret is not null)
            throw new KeycloakConfigException(
                $"{nameof(ClientSecret)} must not be set when client authentication is {ClientAuthentication.Method}");
        if (SignatureAlgorithms.Count == 0)
            throw new KeycloakConfigException("SignatureAlgorithms must be non-empty");
        // 검증기가 공개 JWK 로 검증하지 못하는 이름(대소문자 다름 · none · HS · 오타 · EdDSA)은 모든 토큰을 거부한다 — 여기서 거부한다.
        JwtValidator.RequireSupportedAlgorithms(SignatureAlgorithms);
        // 타임아웃은 HttpClient.Timeout / SocketsHttpHandler.ConnectTimeout에 배선되며 ≤0이면
        // 사용 시점에 raw ArgumentOutOfRangeException을 던진다(Timeout.InfiniteTimeSpan만 예외 허용).
        // 여기서 KeycloakConfigException으로 fail-fast한다(Go의 음수 타임아웃 거부와 동형).
        RequirePositive(ConnectTimeoutMs, nameof(ConnectTimeoutMs));
        RequirePositive(ReadTimeoutMs, nameof(ReadTimeoutMs));
        if (ClockSkewSeconds < 0)
            throw new KeycloakConfigException($"{nameof(ClockSkewSeconds)} must be >= 0");
        // ≥ 1, not ≥ 0 like ClockSkewSeconds: Microsoft.IdentityModel refuses a RefreshInterval under one second with a raw
        // ArgumentOutOfRangeException (IDX10107) when the validator is built — measured, JwksMinRefetchFacadeTests.
        RequirePositive(JwksMinRefetchSeconds, nameof(JwksMinRefetchSeconds));
        // TLS(등록부 http-tls-client-injection-absent). 빈 신뢰 앵커는 모든 요청을 실패시키고, 빈 클라이언트 인증서는 잘못 읽은
        // 설정일 공산이 크다 — 둘 다 첫 요청이 아니라 여기서 거부한다. 개인 키가 없는 인증서는 핸드셰이크에서 조용히 빠져
        // 서버의 거절로만 드러난다. 메시지는 필드와 위치만 싣는다(인증서 내용은 싣지 않는다).
        if (TrustedRootCertificates is { Count: 0 })
            throw new KeycloakConfigException($"{nameof(TrustedRootCertificates)} is empty");
        if (ClientCertificates is { Count: 0 })
            throw new KeycloakConfigException($"{nameof(ClientCertificates)} is empty");
        for (var i = 0; ClientCertificates is not null && i < ClientCertificates.Count; i++)
        {
            if (!ClientCertificates[i].HasPrivateKey)
                throw new KeycloakConfigException($"{nameof(ClientCertificates)}[{i}] has no private key");
        }
        var serverUrl = ServerUrl.TrimEnd('/');
        // 실측: 공백이 섞인 ServerUrl("http://kc example.com")은 생성을 통과한 뒤
        // ClientCredentialsTokenAsync에서 System.UriFormatException으로 공개 API를 빠져나간다.
        // 후행 슬래시를 뗀 값이 절대 http(s) URL이 아니면 KeycloakConfigException으로 fail-fast한다.
        RequireAbsoluteHttpUrl(ServerUrl, serverUrl, nameof(ServerUrl));
        // FrontendUrl 은 ServerUrl 과 같은 규칙 · 같은 정규형이다. 정확히 "" 는 미지정(null)과 같다 — 그때 모든 URL 이 오늘과 같다.
        string? frontendUrl = null;
        if (FrontendUrl is { Length: > 0 } rawFrontend)
        {
            var trimmed = rawFrontend.TrimEnd('/');
            RequireAbsoluteHttpUrl(rawFrontend, trimmed, nameof(FrontendUrl));
            frontendUrl = CanonicalServerUrl(trimmed);
        }
        // 정규형 — 요청이 가는 OIDC 엔드포인트 · JWKS · admin BaseAddress 는 모두 ServerUrl 에서, issuer 와 인가 엔드포인트는
        // FrontendUrl(있으면)에서 나온다(OidcEndpoints.For).
        // 정확히 "" 는 미지정과 같다(go · python 과 같이 ClientId 를 기대한다). 공백만인 값은 리터럴 그대로다.
        return this with
        {
            ServerUrl = CanonicalServerUrl(serverUrl),
            FrontendUrl = frontendUrl,
            ExpectedAudience = ExpectedAudience == "" ? null : ExpectedAudience,
            // 방어 복사 — 호출자가 나중에 원래 컬렉션을 바꿔도 검사를 지난 집합이 쓰인다.
            TrustedRootCertificates = TrustedRootCertificates is null ? null : new X509Certificate2Collection(TrustedRootCertificates),
            ClientCertificates = ClientCertificates is null ? null : new X509Certificate2Collection(ClientCertificates),
        };
    }

    private static void Require(string value, string name)
    {
        if (string.IsNullOrWhiteSpace(value))
            throw new KeycloakConfigException($"Missing required config: {name}");
    }

    // 아홉 언어 공통 규칙 (a)–(f). 기존 두 사유가 먼저라 그 문구는 바뀌지 않는다. System.Uri 가 받아 주는 것을
    // 뒤에서 막는다(net8 · net10 실측): (a) 앞뒤 공백을 떼고 받으므로 트림 전 원입력(raw)에서 본다 · (b) `http:\\kc` ·
    // `http:/\kc` 를 http://kc 로 읽지만 저장값은 그대로라 issuer 가 틀리므로 접두를 문자열로 본다 · (e) 포트 0(`:00`
    // 도) · (f) 쿼리·조각. (d) 빈 host(`http://:8080` · `http:///kc` · `http://@/`)는 TryCreate 가 이미 false 다.
    private static void RequireAbsoluteHttpUrl(string raw, string value, string name)
    {
        // 65536 처럼 범위 밖 포트도 여기서 거절된다 — net8 의 TryCreate 가 false 를 돌려준다(실측).
        if (!Uri.TryCreate(value, UriKind.Absolute, out var uri))
            throw InvalidUrl(name, "not an absolute URI");
        if (uri.Scheme != Uri.UriSchemeHttp && uri.Scheme != Uri.UriSchemeHttps)
            throw InvalidUrl(name, "scheme must be http or https");
        if (raw.Any(c => c <= 0x20 || c == 0x7F))
            throw InvalidUrl(name, "contains whitespace or control characters");
        if (!value.StartsWith("http://", StringComparison.OrdinalIgnoreCase)
            && !value.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
            throw InvalidUrl(name, "must start with http:// or https://");
        // 빈 포트(`host:`)는 1–65535 밖이다 — System.Uri 는 스킴 기본 포트로 받지만 포트 0 과 같은 거부다.
        if (uri.Port == 0 || SplitServerUrl(value).Port is "")
            throw InvalidUrl(name, "port out of range");
        if (value.Contains('?') || value.Contains('#'))
            throw InvalidUrl(name, "query and fragment are not allowed");
        // userinfo 는 Keycloak 이 `iss` 에 쓰지 않는다 — 받으면 모든 토큰이 issuer 불일치다. 메시지에 입력을 싣지 않는다.
        if (SplitServerUrl(value).Authority.Contains('@'))
            throw InvalidUrl(name, "userinfo not allowed");
    }

    /// <summary>Splits a checked ServerUrl with string operations: the scheme (before <c>://</c>), the authority (after it,
    /// up to the first <c>/</c>), the host (the authority minus the port) and the port text — after <c>]</c> for an IPv6
    /// literal, else after the authority's last <c>:</c>; <c>null</c> when there is no <c>:</c> — and the path.</summary>
    private static (string Scheme, string Authority, string Host, string? Port, string Path) SplitServerUrl(string value)
    {
        var sep = value.IndexOf("://", StringComparison.Ordinal);
        var scheme = value[..sep];
        var afterScheme = value[(sep + 3)..];
        var slash = afterScheme.IndexOf('/');
        var authority = slash < 0 ? afterScheme : afterScheme[..slash];
        var path = slash < 0 ? "" : afterScheme[slash..];
        // Uri has validated it: after an IPv6 literal's `]` comes either nothing or `:`, and a host is never empty.
        var portSep = authority.StartsWith('[')
            ? (authority.IndexOf(']') + 1 is var end && end < authority.Length ? end : -1)
            : authority.LastIndexOf(':');
        if (portSep < 0)
            return (scheme, authority, authority, null, path);
        return (scheme, authority, authority[..portSep], authority[(portSep + 1)..], path);
    }

    /// <summary>The canonical ServerUrl (registry <c>config-server-url-issuer-normalisation</c>) — the form Keycloak writes
    /// in <c>iss</c>: scheme lowercased, host verbatim (Keycloak keeps host case), port without leading zeros and dropped
    /// when it is the scheme default (http 80 · https 443), path verbatim. Plain string operations, not
    /// <see cref="Uri"/>'s re-serialisation — that lowercases the host. The input has passed
    /// <see cref="RequireAbsoluteHttpUrl"/>: its port, when written, is non-empty digits that are not all zero.</summary>
    private static string CanonicalServerUrl(string value)
    {
        var (scheme, _, host, port, path) = SplitServerUrl(value);
        var lower = scheme.ToLowerInvariant();
        var portText = "";
        if (port is not null)
        {
            var digits = port.TrimStart('0');
            var isDefault = (lower == "http" && digits == "80") || (lower == "https" && digits == "443");
            portText = isDefault ? "" : ":" + digits;
        }
        return $"{lower}://{host}{portText}{path}";
    }

    /// <summary><paramref name="name"/> is the property refused — <c>ServerUrl</c> or <c>FrontendUrl</c>; the input is never quoted.</summary>
    private static KeycloakConfigException InvalidUrl(string name, string reason) =>
        new($"{name} must be an absolute http(s) URL: {reason}");

    private static void RequirePositive(int value, string name)
    {
        if (value <= 0)
            throw new KeycloakConfigException($"{name} must be > 0 (was {value})");
    }

    public override string ToString() =>
        $"KeycloakConfig {{ ServerUrl = {ServerUrl}, Realm = {Realm}, ClientId = {ClientId}, " +
        $"ClientSecret = {(ClientSecret is null ? "(none)" : Masking.Mask(ClientSecret))}, " +
        $"Scopes = [{string.Join(", ", Scopes)}], " +
        $"ClientAuthentication = {ClientAuthentication?.Method ?? "(default)"} }}";
}

/// <summary>Masks clientSecret when a KeycloakConfig is JSON-serialized via System.Text.Json.
/// NOTE: reflection-based destructuring loggers (Serilog {@}) read raw properties and bypass this
/// converter entirely — do not @-destructure KeycloakConfig.</summary>
internal sealed class KeycloakConfigJsonConverter : JsonConverter<KeycloakConfig>
{
    public override KeycloakConfig Read(ref Utf8JsonReader reader, Type typeToConvert, JsonSerializerOptions options)
        => throw new NotSupportedException("KeycloakConfig is not deserializable from JSON.");

    public override void Write(Utf8JsonWriter writer, KeycloakConfig value, JsonSerializerOptions options)
    {
        writer.WriteStartObject();
        writer.WriteString("serverUrl", value.ServerUrl);
        writer.WriteString("realm", value.Realm);
        writer.WriteString("clientId", value.ClientId);
        if (value.ClientSecret is null) writer.WriteNull("clientSecret");
        else writer.WriteString("clientSecret", Masking.Mask(value.ClientSecret));
        writer.WriteStartArray("scopes");
        foreach (var s in value.Scopes) writer.WriteStringValue(s);
        writer.WriteEndArray();
        if (value.ClientAuthentication is null) writer.WriteNull("clientAuthentication");
        else writer.WriteString("clientAuthentication", value.ClientAuthentication.Method);
        writer.WriteEndObject();
    }
}
