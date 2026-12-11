using Xunit;
using Xzawed.Keycloak;

namespace Xzawed.Keycloak.Sdk.Tests;

public class ConfigRealmDotSegmentTests
{
    static KeycloakConfig Base() => new() { ServerUrl = "https://kc.example.com", Realm = "r", ClientId = "c" };

    [Theory]
    [InlineData(".")]
    [InlineData("..")]
    public void ConfigRealmDotSegment_is_rejected_at_config_time(string realm)
    {
        var ex = Assert.Throws<KeycloakConfigException>(() => (Base() with { Realm = realm }).Normalized());
        Assert.Contains("cannot be \".\" or \"..\"", ex.Message);
        Assert.Contains(nameof(KeycloakConfig.Realm), ex.Message);
    }

    [Theory]
    [InlineData("%2e%2e")]
    [InlineData("a/b")]
    [InlineData("...")]
    [InlineData("myrealm")]
    public void ConfigRealmDotSegment_other_values_stay_accepted(string realm)
    {
        Assert.Equal(realm, (Base() with { Realm = realm }).Normalized().Realm);
    }
}
