# frozen_string_literal: true

require "spec_helper"

# Helpers added after ruby-v1.4.1 that the SDK uses only from inside `KeycloakSdk` — the other eight languages keep the
# same helpers non-public (go lowercase · .NET/kotlin internal · php `@internal` · java package-private · rust non-pub ·
# node non-exported · python `_internal`). Left public they would ship as supported API: the release would carry them
# and removing one later would be a major (precedent: `JwksStore::JWKS_MAX_AGE_SECONDS` in jwks_store_spec).
RSpec.describe KeycloakSdk do
  it "keeps OAuthErrorCode private (not public API)" do
    expect(described_class.constants).not_to include(:OAuthErrorCode)
    expect { described_class::OAuthErrorCode }.to raise_error(NameError, /private constant/)
  end

  it "keeps RedirectUri private (not public API)" do
    expect(described_class.constants).not_to include(:RedirectUri)
    expect { described_class::RedirectUri }.to raise_error(NameError, /private constant/)
  end

  it "keeps JwtRefusal private (not public API)" do
    expect(described_class.constants).not_to include(:JwtRefusal)
    expect { described_class::JwtRefusal }.to raise_error(NameError, /private constant/)
  end

  # The set Config accepts for signature_algorithms (unsupported signature algorithm check) — internal, next to the
  # validator; the accepted names are documented on Config, not exported as a constant.
  it "keeps SIGNATURE_ALGORITHMS private (unsupported signature algorithm set is not public API)" do
    expect(described_class.constants).not_to include(:SIGNATURE_ALGORITHMS)
    expect { described_class::SIGNATURE_ALGORITHMS }.to raise_error(NameError, /private constant/)
  end

  # The grant's secret parameter names live in the private OAuthErrorCode (GRANT_SECRETS), not on AuthClient.
  it "adds no constant to AuthClient after ruby-v1.4.1" do
    expect(described_class::AuthClient.constants).to eq([:OAUTH_CODE])
  end

  # The constant that was public at ruby-v1.4.1 stays public (removing it is a major).
  it "keeps AuthClient::OAUTH_CODE public with its shape" do
    expect(described_class::AuthClient::OAUTH_CODE).to eq(/\A[a-z_]{1,64}\z/)
  end
end
