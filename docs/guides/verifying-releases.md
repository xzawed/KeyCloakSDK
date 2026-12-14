# Verifying a release
<!-- doc-budget: max-bytes=8719 -->
<!-- 8432 → 8719 (2026-12-15, +287B · check-docs 가 잰 적재): 규약 (1) — 교환이다. 지운 거짓: .NET · PHP · Ruby 「증명 없음」(1.1.0 · 1.6.0 · 1.5.0 부터 있다 — 등록부 four-lanes-provenance-unproven-on-published-bytes); 증가분은 레인별 검증 대상 · 서명자 · 태그이고 그 경계를 test-check-published-provenance.sh 가 가드의 FIRST_ATTESTED 와 대조한다. -->


Every SDK in this repository is built and published by a GitHub Actions workflow from a release tag.
What you can check depends on the registry and, for some SDKs, the version. This page gives the
command for each and says what it does **not** prove.

Replace `<version>` with the version you use. `<commit>` is the commit of that release's tag —
release tags are lightweight, so this prints it directly:

```sh
git ls-remote https://github.com/xzawed/KeyCloakSDK refs/tags/<tag>
```

## At a glance

| SDK | Registry | Signed provenance | What you can check |
|---|---|---|---|
| Java · Kotlin | Maven Central | GitHub build provenance on every jar since 1.0.2 | PGP signature on every file · provenance on jars |
| Python | PyPI | PEP 740 attestations on wheel and sdist | publisher: this repository, `python-release.yml`, the tag |
| Node.js | npm | SLSA provenance | registry signature · provenance |
| Go | proxy.golang.org | — | checksum database: everyone gets the same bytes, equal to the tag |
| .NET | NuGet | on the DLLs since 1.1.0 | NuGet.org repository signature (not an author signature) |
| PHP | Packagist | on the source files since 1.6.0 | the locked commit equals the mirror tag, whose tree equals the monorepo tag |
| Rust | crates.io | — (after 1.2.0) | registry checksum · byte-identical rebuild from the tag |
| Ruby | RubyGems | on the gem since 1.5.0 | registry checksum · byte-identical rebuild from the tag |

## Java and Kotlin — Maven Central

**PGP.** Every file on Central has a detached `.asc` signature. The signing key is Ed25519,
fingerprint `95FC 7381 2A90 3BAA D9DD  45B8 4D4C 8A03 F0C7 4216`, expiring 2029-08-07. It is on
keyserver.ubuntu.com (not keys.openpgp.org) and certified by nobody else, so `gpg` warns: the keyserver
does not vouch for its owner — compare the fingerprint with this page, served from the repository.

```sh
gpg --keyserver hkps://keyserver.ubuntu.com --recv-keys 95FC73812A903BAAD9DD45B84D4C8A03F0C74216
gpg --verify keycloak-sdk-core-<version>.jar.asc keycloak-sdk-core-<version>.jar
```

**Build provenance.** The release workflow attests every jar it uploads. With the GitHub CLI signed in:

```sh
gh attestation verify keycloak-sdk-core-<version>.jar --repo xzawed/KeyCloakSDK \
  --signer-workflow xzawed/KeyCloakSDK/.github/workflows/release.yml \
  --source-ref refs/tags/v<version> --source-digest <commit> \
  --deny-self-hosted-runners
```

For Kotlin use `.github/workflows/kotlin-release.yml` and `refs/tags/kotlin-v<version>`. Always pin
`--source-ref` and `--source-digest`: a re-release whose jars are byte-identical to the previous one
carries an attestation from each release, and `--repo` alone accepts either.

Without a GitHub login, fetch the attestation from the public API (60 unauthenticated requests an
hour) and hand it to the CLI, which then verifies offline:

```sh
sha=$(sha256sum keycloak-sdk-core-<version>.jar | cut -d' ' -f1)   # macOS: shasum -a 256
curl -s "https://api.github.com/repos/xzawed/KeyCloakSDK/attestations/sha256:$sha" \
  | jq -c '.attestations[].bundle' > bundles.jsonl
gh attestation verify keycloak-sdk-core-<version>.jar --repo xzawed/KeyCloakSDK --bundle bundles.jsonl \
  --signer-workflow xzawed/KeyCloakSDK/.github/workflows/release.yml \
  --source-ref refs/tags/v<version> --source-digest <commit> --deny-self-hosted-runners
```

Keep every bundle (`.attestations[]`, not the first): a byte-identical jar carries one attestation per
release, and the API does not promise their order — the pins pick the right one.

Not covered: the POMs (and Kotlin's `.module`) have PGP signatures but no provenance; versions before
1.0.2 have no provenance; Kotlin's artifacts come with `.md5`/`.sha1` checksum files but no `.sha256`.

## Python — PyPI

Both the wheel and the sdist carry PEP 740 attestations made by trusted publishing. From a virtual
environment:

```sh
pip install pypi-attestations
pypi-attestations verify pypi --repository https://github.com/xzawed/KeyCloakSDK \
  pypi:keycloak_sdk-<version>-py3-none-any.whl
pypi-attestations verify pypi --repository https://github.com/xzawed/KeyCloakSDK \
  pypi:keycloak_sdk-<version>.tar.gz
```

To pin the workflow and the tag as well, download the file, save its attestation next to it as
`<file>.publish.attestation`, and check the signing identity:

```sh
pip download keycloak-sdk==<version> --no-deps --only-binary :all:
curl -s https://pypi.org/integrity/keycloak-sdk/<version>/keycloak_sdk-<version>-py3-none-any.whl/provenance \
  | jq '.attestation_bundles[0].attestations[0]' > keycloak_sdk-<version>-py3-none-any.whl.publish.attestation
pypi-attestations verify attestation \
  --identity https://github.com/xzawed/KeyCloakSDK/.github/workflows/python-release.yml@refs/tags/py-v<version> \
  keycloak_sdk-<version>-py3-none-any.whl
```

Not covered: `verify pypi` checks the repository, not the workflow or tag (the identity check above
does); this is a publish attestation, not SLSA build provenance; `pip` does not check attestations.

## Node.js — npm

```sh
npm install @xzawed/keycloak-sdk@<version>
npm audit signatures
```

`npm audit signatures` checks the registry signature of every package it installed, and a provenance
attestation wherever a package published one — this SDK does; many dependencies do not, and still pass.
`npm view @xzawed/keycloak-sdk@<version> dist.attestations` shows the SLSA provenance, which names
`node-release.yml` and the `node-v<version>` tag.

Not covered: the audit reports on the whole dependency tree rather than this one package.

## Go

```sh
go get github.com/xzawed/KeyCloakSDK/go@v<version>
go mod verify
```

The `go` command checks the module against the checksum database (`sum.golang.org`) unless `GOSUMDB` is
turned off. To recompute the hash from the tag itself instead of the proxy, compare the `Sum` from

```sh
GOPROXY=direct GOSUMDB=off go mod download -json github.com/xzawed/KeyCloakSDK/go@v<version>
```

with the line `go get` wrote to `go.sum`. Not covered: there is no build provenance — the guarantee is
that everyone gets the same bytes and that they equal the tag.

## .NET — NuGet

```sh
dotnet nuget verify --all Xzawed.Keycloak.Sdk.<version>.nupkg
```

It reports `Signature type: Repository`: NuGet.org's signature that it received the package under
the owner `xzawed`. Since 1.1.0 each `lib/<tfm>/*.dll` inside carries build provenance (not the
`.nupkg`: that signature changes its bytes) — the Java command, `dotnet-release.yml`,
`refs/tags/dotnet-v<version>`. Not covered: no author signature; the `commit` in the nuspec's
`repository` element is self-reported.

## PHP — Packagist

Packagist serves the package from the mirror repository `xzawed/keycloak-sdk-php`, and Composer locks
a commit. The `reference` of `xzawed/keycloak-sdk` in `composer.lock` equals

```sh
git ls-remote https://github.com/xzawed/keycloak-sdk-php refs/tags/v<version>
```

and that commit's tree equals the `php/` directory of this repository's tag — in a clone,
`git rev-parse php-v<version>:php`. Since 1.6.0 `composer.json` and each `src/**/*.php` in the mirror
tag's zipball carry build provenance (the Java command, `php-release.yml`,
`refs/tags/php-v<version>`). Not covered: the other files and the mirror commit are unsigned, and
Packagist publishes no archive checksum (`dist.shasum` is empty).

## Rust — crates.io

Cargo checks every download against the index checksum. To tie the crate to the tag, rebuild it with
the cargo version shown in the release run's log:

```sh
git clone -c core.autocrlf=false https://github.com/xzawed/KeyCloakSDK
cd KeyCloakSDK && git checkout rust-v<version> && cd rust
cargo +<toolchain> package --no-verify --locked
sha256sum target/package/keycloak-sdk-<version>.crate
```

The hash equals the index `cksum`. Another cargo version writes different timestamps into the
archive, and a CRLF checkout changes the files. Not covered: no signature; provenance only
after 1.2.0 (`rust-release.yml`, `refs/tags/rust-v<version>`).

## Ruby — RubyGems

```sh
gem fetch keycloak-sdk -v <version>
sha256sum keycloak-sdk-<version>.gem
```

The hash equals the `sha` that `https://rubygems.org/api/v1/versions/keycloak-sdk.json` lists for that
version. To tie it to the tag, `git archive ruby-v<version> ruby` and run `gem build keycloak-sdk.gemspec`
in the extracted `ruby/` with the RubyGems version recorded in the gem's metadata
(`rubygems_version`): the result is byte-identical. Since 1.5.0 the gem carries build provenance (the
Java command, `ruby-release.yml`, `refs/tags/ruby-v<version>`). Not covered: the gem is
unsigned (`gem install --trust-policy HighSecurity` refuses it).
