package keycloak

import (
	"runtime/debug"
	"strings"
	"sync"
)

const (
	modulePath    = "github.com/xzawed/KeyCloakSDK/go"
	userAgentName = "keycloak-sdk-go"
)

// userAgent is the User-Agent of every request the SDK sends: "keycloak-sdk-go/<version>", or the name alone when the
// build does not say which version of the module it holds. A Go module has no version in its source (the tag is the
// version), so it is read from the consumer's build information.
var userAgent = sync.OnceValue(func() string {
	info, _ := debug.ReadBuildInfo()
	return userAgentFrom(info)
})

func userAgentFrom(info *debug.BuildInfo) string {
	if info == nil {
		return userAgentName
	}
	for _, dep := range info.Deps {
		if dep.Path != modulePath {
			continue
		}
		if dep.Replace != nil {
			return userAgentName // a local or forked copy: the required version is not what was built
		}
		version := strings.TrimPrefix(dep.Version, "v")
		if version == "" || strings.ContainsFunc(version, notVersionChar) {
			return userAgentName
		}
		return userAgentName + "/" + version
	}
	return userAgentName
}

// notVersionChar reports a character a semantic version does not use. "(devel)" is not a version.
func notVersionChar(r rune) bool {
	return !(r >= '0' && r <= '9' || r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r == '.' || r == '-' || r == '+')
}
