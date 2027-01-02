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

    /// <summary>The client every auth and JWKS request goes through — over the SDK's own handler (<c>KeycloakClient.Create</c>)
    /// or over one a caller gave (<see cref="ClientOver"/>), so the two cannot drift apart.</summary>
    internal static HttpClient CreateClient(HttpMessageHandler handler, bool disposeHandler, int readTimeoutMs) =>
        new(handler, disposeHandler)
        {
            Timeout = TimeSpan.FromMilliseconds(readTimeoutMs),
            // Token, introspection and logout responses are buffered whole (Duende's extension methods and PostAsync read
            // with ResponseContentRead) — this bounds that buffer. Measured before: a usable token followed by 32 MiB of
            // whitespace was accepted on every lane (peak 35 → 195 MB). Not on the admin client: it is built separately.
            MaxResponseContentBufferSize = AuthClient.MaxTokenResponseBytes,
            DefaultRequestHeaders = { UserAgent = { UserAgent } },
        };

    /// <summary>A client over the handler a caller gave a public constructor, with redirects turned off on it. The handler
    /// stays the caller's to dispose.</summary>
    /// <exception cref="KeycloakConfigException">The chain of <see cref="DelegatingHandler"/>s has no end, or its last
    /// handler follows redirects and can no longer be changed.</exception>
    internal static HttpClient ClientOver(HttpMessageHandler handler, int readTimeoutMs = KeycloakConfig.DefaultReadTimeoutMs)
    {
        ArgumentNullException.ThrowIfNull(handler);
        TurnRedirectsOff(handler);
        return CreateClient(handler, disposeHandler: false, readTimeoutMs);
    }

    // A finished HttpClient hides its handler, and a request has no redirect switch (measured) — the handler is the only place.
    // A handler already set that way is left alone: the setter throws once a request went out, even for the same value.
    // Another kind of handler (a test double, WinHttpHandler) shows no such setting here and is used as it is — documented.
    private static void TurnRedirectsOff(HttpMessageHandler handler)
    {
        var last = handler;
        while (last is DelegatingHandler outer)
            last = outer.InnerHandler ?? throw new KeycloakConfigException("the http handler chain ends in a DelegatingHandler without an InnerHandler");
        try
        {
            if (last is SocketsHttpHandler { AllowAutoRedirect: true } sockets)
                sockets.AllowAutoRedirect = false;
            else if (last is HttpClientHandler { AllowAutoRedirect: true } client)
                client.AllowAutoRedirect = false;
        }
        catch (InvalidOperationException e)   // it has sent a request, or is disposed
        {
            throw new KeycloakConfigException("the http handler follows redirects and can no longer be changed; set AllowAutoRedirect = false before its first use", e);
        }
    }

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
