package keycloak

import (
	"context"
	"fmt"
	"sync"
	"time"

	"golang.org/x/sync/singleflight"
)

// Client is the unified SDK entry point. New assembles Auth immediately; Admin
// is created lazily on first Admin call (it requires clientSecret, TLSClientAuth or PrivateKeyJWT). Close
// releases created sub-resources.
type Client struct {
	cfg  Config
	Auth *AuthClient

	mu    sync.Mutex
	admin *AdminClient
	group singleflight.Group
}

// String keeps the client secret out of `%v`/`%+v`/`%s`/`%q`. ⚠️ Without it fmt dumps the unexported
// cfg field by reflection and never reaches Config.String() — measured 2026-09-26: every verb printed
// the secret. Pointer receiver: Client holds a mutex, so a value cannot be copied (go vet copylocks).
func (c *Client) String() string { return "Client{" + c.cfg.String() + "}" }

// GoString is the `%#v` hook — `%#v` does not use Stringer.
func (c *Client) GoString() string { return c.String() }

// Format keeps the non-string verbs (%d %b %e …) off the client secret — see formatMasked.
func (c *Client) Format(f fmt.State, verb rune) { formatMasked(f, verb, c, c.String()) }

// New validates the config and assembles the auth facade. Admin is deferred, so
// a public/PKCE client without a secret can still use Auth.
func New(cfg Config) (*Client, error) {
	key, err := cfg.checked(true)
	if err != nil {
		return nil, err
	}
	cfg = cfg.withDefaults().withAssertionKey(key)
	ep := oidcEndpoints(cfg)
	v := newValidator(validatorOptions{
		// withDefaults has already resolved ExpectedAudience to ClientID when unset.
		jwksURI: ep.jwks, issuer: ep.issuer, audience: cfg.ExpectedAudience,
		// The access validator Validate uses — ValidateIDToken (and ExchangeCode through it) derives the id_token
		// validator with forIDToken, sharing this one's key store.
		kind:        kindAccess,
		allowedAlgs: cfg.signatureAlgorithms(), clockSkewSec: cfg.ClockSkew,
		minRefetch: time.Duration(cfg.JwksMinRefetch) * time.Second,
		// Bound the JWKS fetch by the configured read timeout (a hung IdP must not
		// block Validate forever — the same invariant as the admin/auth clients).
		httpClient: cfg.httpClient(),
	})
	return &Client{cfg: cfg, Auth: newAuthClient(cfg, v)}, nil
}

// Admin returns the admin facade, creating and authenticating it on first call
// and caching it thereafter. Concurrent first calls collapse via single-flight;
// a failed creation is not cached (retryable). Requires clientSecret, or ClientAuthentication TLSClientAuth or
// PrivateKeyJWT.
func (c *Client) Admin(ctx context.Context) (*AdminClient, error) {
	c.mu.Lock()
	a := c.admin
	c.mu.Unlock()
	if a != nil {
		return a, nil
	}
	if err := ctx.Err(); err != nil { // a caller that has already given up starts nothing
		return nil, abandoned(err)
	}
	// singleflight는 Do가 반환되면 키를 즉시 해제하므로, 첫 배치 완료 직후 c.admin 세팅 전에 도착한
	// 호출이 두 번째 배치를 시작해 admin 클라이언트를 중복 생성(로그인·커넥션풀 누출)할 수 있다.
	// 캐시를 플라이트 '안에서' 다시 확인(double-checked)해 중복 생성을 막고 c.admin도 여기서 세팅한다.
	// 생성은 호출자 누구의 취소에도 묶이지 않는다(값은 유지 — 로그인은 Config.ReadTimeout 이 묶는다). 첫 호출자의
	// ctx 로 돌던 때는 그 호출자가 포기하면 같이 기다리던 호출자까지 「context canceled」로 실패했다(실측).
	detached := context.WithoutCancel(ctx)
	ch := c.group.DoChan("admin", func() (any, error) {
		c.mu.Lock()
		existing := c.admin
		c.mu.Unlock()
		if existing != nil {
			return existing, nil
		}
		created, cerr := newAdminClient(detached, c.cfg)
		if cerr != nil {
			return nil, cerr
		}
		c.mu.Lock()
		c.admin = created
		c.mu.Unlock()
		return created, nil
	})
	r, err := awaitShared(ctx, ch)
	if err != nil {
		return nil, abandoned(err)
	}
	if r.Err != nil {
		return nil, r.Err
	}
	return r.Val.(*AdminClient), nil
}

// Close releases created sub-resources — admin only if it was created, auth always.
func (c *Client) Close() error {
	c.mu.Lock()
	a := c.admin
	c.mu.Unlock()
	if a != nil {
		_ = a.Close()
	}
	return c.Auth.Close()
}
