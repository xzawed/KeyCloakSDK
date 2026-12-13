using Xunit;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>The strict decoder behind a create's id (registry <c>admin-created-id-encoding-divergent</c>), on segments
/// <see cref="System.Uri"/> never hands it: a path from <c>Uri.AbsolutePath</c> has every bad <c>%</c> re-escaped as
/// <c>%25</c>, so the bad-escape refusals are reachable only here. A refusal returns the segment as it came.</summary>
public sealed class CreatedIdDecodeSegmentTests
{
    [Theory]
    [InlineData("a%zz", "a%zz")]     // not hex
    [InlineData("a%1z", "a%1z")]     // second digit not hex
    [InlineData("a%2", "a%2")]       // truncated
    [InlineData("a%", "a%")]         // nothing after
    [InlineData("%E9", "%E9")]       // invalid UTF-8
    [InlineData("%C0%AF", "%C0%AF")] // overlong
    [InlineData("plus+x", "plus+x")] // + is not a space
    [InlineData("a%2Eb%2e", "a.b.")] // either case
    [InlineData("", "")]
    public void CreatedId_decodes_a_segment_strictly(string segment, string decoded)
        => Assert.Equal(decoded, AdminClient.DecodeSegment(segment));

    [Fact]
    public void CreatedId_decodes_a_segment_to_UTF8_from_any_char()
    {
        var eAcute = ((char)0xE9).ToString();
        Assert.Equal(eAcute + "-" + eAcute, AdminClient.DecodeSegment(eAcute + "-%C3%A9"));
    }
}
