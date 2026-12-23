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

    /// <summary>An unpaired surrogate has no UTF-8 — it went out as U+FFFD (<c>%EF%BF%BD</c>), another realm's name. Built from
    /// chars: an attribute's metadata cannot hold one.</summary>
    [Fact]
    public void ConfigRealm_without_a_utf8_encoding_is_rejected_at_config_time()
    {
        foreach (var realm in new[] { new string((char)0xD800, 1), "a" + (char)0xDC00, "" + (char)0xDC00 + (char)0xD800 })
        {
            var ex = Assert.Throws<KeycloakConfigException>(() => (Base() with { Realm = realm }).Normalized());
            Assert.Equal("Realm has no valid UTF-8 encoding", ex.Message);
        }
        var valid = char.ConvertFromUtf32(0x1F600) + (char)0xFFFD + (char)0xE9;
        Assert.Equal(valid, (Base() with { Realm = valid }).Normalized().Realm);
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
