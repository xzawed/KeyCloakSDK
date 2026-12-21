namespace Xzawed.Keycloak;

/// <summary>How the client authenticates to the token, introspection and logout endpoints when that is not the client
/// secret — set on <see cref="KeycloakConfig.ClientAuthentication"/>. Unset (<c>null</c>) is the default: the client secret
/// when one is configured (HTTP Basic on the grants and introspection, the form on logout), otherwise <c>client_id</c> alone
/// in the form (a public client).</summary>
/// <remarks>A closed set: the constructor is internal, so every method is one of the static members here. A later method that
/// needs parameters (a key, an algorithm, a key id) is added as a new static member without changing this one.</remarks>
public abstract class ClientAuthentication
{
    internal ClientAuthentication(string method) => Method = method;

    /// <summary>The OAuth client authentication method name (RFC 8414 / RFC 8705), e.g. <c>tls_client_auth</c>.</summary>
    public string Method { get; }

    /// <summary>Mutual-TLS client authentication (RFC 8705 §2, Keycloak's <c>client-x509</c> authenticator): the client is
    /// confidential but proves itself with its TLS client certificate, not a secret. Requests send <c>client_id</c> in the
    /// form and no <c>Authorization</c> header or <c>client_secret</c>; the admin facade builds without a secret.
    /// <see cref="KeycloakConfig.ClientSecret"/> must not be set (<c>ClientSecret must not be set when client authentication
    /// is tls_client_auth</c>). The certificate may come from <see cref="KeycloakConfig.ClientCertificates"/> or from
    /// something in front of the SDK (a mesh or proxy), so none is required here.</summary>
    public static ClientAuthentication TlsClientAuth { get; } = new TlsClientAuthentication();

    /// <summary>The <see cref="Method"/> name.</summary>
    public override string ToString() => Method;
}

/// <summary>RFC 8705 §2 <c>tls_client_auth</c> — <see cref="ClientAuthentication.TlsClientAuth"/>.</summary>
internal sealed class TlsClientAuthentication : ClientAuthentication
{
    internal TlsClientAuthentication() : base("tls_client_auth") { }
}
