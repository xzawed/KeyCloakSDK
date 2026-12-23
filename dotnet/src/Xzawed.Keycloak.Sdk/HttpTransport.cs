using System.Net.Http.Headers;
using System.Reflection;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace Xzawed.Keycloak;

/// <summary>Shared transport handler factory. Both the facade HttpClient and the admin
/// BearerHandler's inner handler are built here so the SSRF hardening below cannot drift
/// between them.</summary>
internal static class HttpTransport
{
    /// <summary>The User-Agent of every request the SDK's own clients send: <c>keycloak-sdk-dotnet/&lt;version&gt;</c>. The
    /// informational version carries a pre-release suffix, which the assembly version drops, and a <c>+commit</c> the header
    /// does not need.</summary>
    internal static readonly ProductInfoHeaderValue UserAgent = new("keycloak-sdk-dotnet",
        typeof(HttpTransport).Assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>()!
            .InformationalVersion.Split('+')[0]);

    internal static SocketsHttpHandler CreateHandler(KeycloakConfig cfg)
    {
        var handler = CreateBaseHandler(cfg);
        // TLS (registry http-tls-client-injection-absent) — on both handlers, so every lane presents the same identity and
        // trusts the same roots. Unset leaves SslOptions exactly as before.
        if (cfg.ClientCertificates is { } certs)
            handler.SslOptions.ClientCertificates = new X509CertificateCollection(certs);
        if (cfg.TrustedRootCertificates is { } roots)
        {
            // A chain policy carries its own revocation mode (default Online) and SslStream then ignores
            // CertificateRevocationCheckMode, so copy the handler's (NoCheck by default): giving roots changes what is trusted,
            // not whether revocation is checked. The server-auth EKU is required as without a policy. Hostname verification is
            // separate from the chain and stays on.
            var policy = new X509ChainPolicy
            {
                TrustMode = X509ChainTrustMode.CustomRootTrust,
                RevocationMode = handler.SslOptions.CertificateRevocationCheckMode,
            };
            policy.ApplicationPolicy.Add(new Oid("1.3.6.1.5.5.7.3.1"));
            policy.CustomTrustStore.AddRange(roots);
            handler.SslOptions.CertificateChainPolicy = policy;
        }
        return handler;
    }

    private static SocketsHttpHandler CreateBaseHandler(KeycloakConfig cfg) => new()
    {
        // PooledConnectionLifetime recycles connections so a long-lived client still picks up
        // DNS changes (the IHttpClientFactory concern).
        PooledConnectionLifetime = TimeSpan.FromMinutes(5),
        ConnectTimeout = TimeSpan.FromMilliseconds(cfg.ConnectTimeoutMs),
        // SSRF hardening: never follow redirects on back-channel requests. AllowAutoRedirect
        // defaults to TRUE, so an unexpected 3xx from a token/JWKS endpoint would make the SDK
        // fetch an attacker-chosen URL — possibly internal — while carrying our headers.
        // Isomorphic with Rust (redirect::Policy::none()), Ruby and Go (ErrUseLastResponse).
        // The OIDC authorization-code redirect_uri is a browser front-channel concern, unaffected.
        AllowAutoRedirect = false,
        // A response refused before its end — a token, introspection or logout body over the 1 MiB cap, a JWKS
        // document over 51,200 bytes — was read on after the refusal, up to MaxResponseDrainSize (1 MiB by default, for up
        // to 2 s), to reuse the connection: the caps bounded what was kept, not what was read (measured: a 32 MiB chunked
        // token body read 2,097,588 bytes, and a body ending inside that 1 MiB was read whole and its connection reused —
        // DrainAfterRejectionTests). 0 closes the connection instead. A response read to its end is pooled as before. The
        // admin bodies the SDK stops reading — a write's 2xx body, an error body past its cap — rely on it too: disposing an
        // unfinished body closes its connection (AdminResponseBody).
        MaxResponseDrainSize = 0,
    };
}
