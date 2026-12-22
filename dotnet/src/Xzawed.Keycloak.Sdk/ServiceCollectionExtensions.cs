using Microsoft.Extensions.DependencyInjection;

namespace Xzawed.Keycloak;

/// <summary>DI integration. Registers a singleton KeycloakClient built from the config.</summary>
public static class ServiceCollectionExtensions
{
    public static IServiceCollection AddKeycloak(this IServiceCollection services, KeycloakConfig config)
    {
        var normalized = config.Normalized();
        services.AddSingleton(normalized);
        services.AddSingleton(_ => KeycloakClient.Create(normalized));
        return services;
    }

    /// <summary>Registers the same two singletons as <see cref="AddKeycloak(IServiceCollection, KeycloakConfig)"/>, with the
    /// config taken from the container — for example
    /// <c>services.AddKeycloak(sp =&gt; sp.GetRequiredService&lt;IOptions&lt;KeycloakConfig&gt;&gt;().Value)</c> after
    /// <c>services.Configure&lt;KeycloakConfig&gt;(configuration.GetSection("Keycloak"))</c>. The factory runs when
    /// <see cref="KeycloakConfig"/> or <see cref="KeycloakClient"/> is first resolved, and once only if that succeeds (the
    /// container caches no failure — a resolution after a throw runs it again). A missing or invalid setting therefore
    /// throws <see cref="KeycloakConfigException"/> there, not at registration; a factory that returns <c>null</c> throws
    /// <c>AddKeycloak config factory returned null</c>.
    /// <para>⚠️ Configuration binding adds to a list's default instead of replacing it: <c>SignatureAlgorithms:0 = ES256</c>
    /// binds as <c>["RS256", "ES256"]</c>, so RS256 stays accepted. To pin the algorithms, set
    /// <see cref="KeycloakConfig.SignatureAlgorithms"/> in the factory (<c>... .Value with { SignatureAlgorithms = new[] { "ES256" } }</c>).</para></summary>
    public static IServiceCollection AddKeycloak(this IServiceCollection services, Func<IServiceProvider, KeycloakConfig> configFactory)
    {
        ArgumentNullException.ThrowIfNull(configFactory);
        services.AddSingleton(sp => (configFactory(sp)
            ?? throw new KeycloakConfigException("AddKeycloak config factory returned null")).Normalized());
        services.AddSingleton(sp => KeycloakClient.Create(sp.GetRequiredService<KeycloakConfig>()));
        return services;
    }
}
