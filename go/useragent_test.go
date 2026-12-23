package keycloak

import (
	"context"
	"encoding/base64"
	"net/http"
	"net/http/httptest"
	"path"
	"runtime/debug"
	"slices"
	"sync"
	"testing"
)

// Every request the SDK sends carries the one User-Agent, whichever library sends it (x/oauth2, net/http, resty).
func TestUserAgentOnEveryLane(t *testing.T) {
	var mu sync.Mutex
	var paths, agents []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		paths, agents = append(paths, path.Base(r.URL.Path)), append(agents, r.Header.Get("User-Agent"))
		mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		switch path.Base(r.URL.Path) {
		case "token":
			_, _ = w.Write([]byte(`{"access_token":"AT","token_type":"Bearer","expires_in":300}`))
		case "introspect":
			_, _ = w.Write([]byte(`{"active":false}`))
		case "certs":
			_, _ = w.Write([]byte(`{"keys":[]}`))
		case "logout":
			w.WriteHeader(http.StatusNoContent)
		default:
			_, _ = w.Write([]byte(`{"id":"u1"}`))
		}
	}))
	defer srv.Close()
	ctx := context.Background()
	kc, err := New(Config{ServerURL: srv.URL, Realm: "r", ClientID: "c", ClientSecret: "s"})
	if err != nil {
		t.Fatal(err)
	}
	defer kc.Close()
	if _, err := kc.Auth.ClientCredentialsToken(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := kc.Auth.Introspect(ctx, "t"); err != nil {
		t.Fatal(err)
	}
	if err := kc.Auth.Logout(ctx, "rt"); err != nil {
		t.Fatal(err)
	}
	b64 := base64.RawURLEncoding.EncodeToString
	if _, err := kc.Auth.Validate(ctx, b64([]byte(`{"alg":"RS256","kid":"k1"}`))+"."+b64([]byte(`{"sub":"u"}`))+".c2ln"); err == nil {
		t.Fatal("a token no key signed was accepted")
	}
	admin, err := kc.Admin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := admin.Users.Get(ctx, "u1"); err != nil {
		t.Fatal(err)
	}
	if want := []string{"token", "introspect", "logout", "certs", "token", "u1"}; !slices.Equal(paths, want) {
		t.Fatalf("requests %v, want %v", paths, want)
	}
	for i, got := range agents {
		if got != userAgent() {
			t.Errorf("%s: User-Agent %q, want %q", paths[i], got, userAgent())
		}
	}

	admin.Raw().RestyClient().SetHeader("User-Agent", "mine/1")
	if _, err := admin.Users.Get(ctx, "u1"); err != nil {
		t.Fatal(err)
	}
	if got := agents[len(agents)-1]; got != "mine/1" {
		t.Errorf("a User-Agent set through Raw() was replaced: %q", got)
	}
}

func TestUserAgentVersionComesFromTheConsumersBuild(t *testing.T) {
	dep := func(version string) *debug.BuildInfo {
		return &debug.BuildInfo{Deps: []*debug.Module{{Path: "example.com/x", Version: "v9.9.9"}, {Path: modulePath, Version: version}}}
	}
	replaced := dep("v1.4.0")
	replaced.Deps[1].Replace = &debug.Module{Path: "../fork"}
	for _, c := range []struct {
		name string
		info *debug.BuildInfo
		want string
	}{
		{"released", dep("v1.4.0"), "keycloak-sdk-go/1.4.0"},
		{"pseudo-version", dep("v1.4.1-0.20261223004816-557cbd849bf2"), "keycloak-sdk-go/1.4.1-0.20261223004816-557cbd849bf2"},
		{"replaced", replaced, "keycloak-sdk-go"},
		{"devel", dep("(devel)"), "keycloak-sdk-go"},
		{"no version", dep(""), "keycloak-sdk-go"},
		{"not a dependency", &debug.BuildInfo{}, "keycloak-sdk-go"},
		{"no build info", nil, "keycloak-sdk-go"},
	} {
		if got := userAgentFrom(c.info); got != c.want {
			t.Errorf("%s: %q, want %q", c.name, got, c.want)
		}
	}
}
