package keycloak

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// A JSON object that names a member more than once, at any depth, cannot be used. Names compare after JSON
// unescaping. The same name in a different object is fine. At 200 the Content-Type gate comes before the body is
// judged, and only SP and HTAB are trimmed from the media type (jsonMedia).

const (
	rmPlant      = "zq9name"
	rmValue      = "zq9value"
	rmOther      = "zq9other"
	rmTokSuffix  = "token response names a member more than once"
	rmIntSuffix  = "introspection response names a member more than once"
	rmNotUTF8Tok = "token response is not valid UTF-8"
	rmNotUTF8Int = "introspection response is not valid UTF-8"
	rmSurTok     = "token response holds an unpaired surrogate escape"
	rmSurInt     = "introspection response holds an unpaired surrogate escape"
)

type rmCell struct {
	name        string
	status      int
	ctype       string
	ctypes      []string // when non-nil, each entry is its own Content-Type field line (Header.Add)
	token       []byte
	intro       []byte
	ok          bool
	oauth       string // OAuthError the refusal must carry; empty means none
	tokenSuffix string
	introSuffix string
	hide        []string          // absent from the message and every reachable field
	notUTF8Word bool              // the not-UTF-8 sentence must not win over the Content-Type gate
	piece       map[string]string // lane → text the rendering must contain
}

func rmTok(extra string) []byte {
	return []byte(`{"access_token":"` + ictAdminToken + `","token_type":"Bearer","expires_in":300` + extra + `}`)
}

func rmIntro(extra string) []byte {
	return []byte(`{"active":true` + extra + `}`)
}

func rmBoth(name string, status int, body []byte, tokenSuffix, introSuffix string, hide []string) rmCell {
	return rmCell{name: name, status: status, ctype: "application/json", token: body, intro: body,
		tokenSuffix: tokenSuffix, introSuffix: introSuffix, hide: hide}
}

func rmRefusalCells() []rmCell {
	hidePlant := []string{rmPlant, rmValue, rmOther}
	badUTF8 := append(append([]byte(`{"error":"invalid_grant","error_description":"`), 0xC3, 0x28), `"}`...)
	surrogate := []byte(`{"error":"invalid_grant","error_description":"\ud800"}`)
	repeatedErr := []byte(`{"error":"invalid_grant","error":"temporarily_unavailable","zq9name":"zq9value","zq9name":"zq9other"}`)
	repeatedOther := []byte(`{"error":"invalid_grant","zq9name":"zq9value","zq9name":"zq9other"}`)
	top := `,"zq9name":"zq9value","zq9name":"zq9other"`
	return []rmCell{
		{name: "top", status: 200, ctype: "application/json", token: rmTok(top), intro: rmIntro(top),
			tokenSuffix: rmTokSuffix, introSuffix: rmIntSuffix, hide: hidePlant},
		{name: "nested", status: 200, ctype: "application/json",
			token: rmTok(`,"p":{"zq9name":"zq9value","zq9name":"zq9other"}`), intro: rmIntro(`,"p":{"zq9name":"zq9value","zq9name":"zq9other"}`),
			tokenSuffix: rmTokSuffix, introSuffix: rmIntSuffix, hide: hidePlant},
		{name: "array", status: 200, ctype: "application/json",
			token: rmTok(`,"q":[{"zq9name":"zq9value","zq9name":"zq9other"}]`), intro: rmIntro(`,"q":[{"zq9name":"zq9value","zq9name":"zq9other"}]`),
			tokenSuffix: rmTokSuffix, introSuffix: rmIntSuffix, hide: hidePlant},
		{name: "escaped", status: 200, ctype: "application/json",
			token: rmTok(`,"zq9name":"zq9value","\u007aq9name":"zq9other"`), intro: rmIntro(`,"zq9name":"zq9value","\u007aq9name":"zq9other"`),
			tokenSuffix: rmTokSuffix, introSuffix: rmIntSuffix, hide: hidePlant},
		{name: "escaped-error", status: 200, ctype: "application/json",
			token:       rmTok(`,"error":"invalid_grant","\u0065rror":"server_error"`),
			intro:       rmIntro(`,"error":"invalid_grant","\u0065rror":"server_error"`),
			tokenSuffix: rmTokSuffix, introSuffix: rmIntSuffix, hide: []string{"invalid_grant", "server_error"}},
		{name: "empty-last-error", status: 200, ctype: "application/json",
			token: rmTok(`,"error":"invalid_grant","error":""`), intro: rmIntro(`,"error":"invalid_grant","error":""`),
			tokenSuffix: rmTokSuffix, introSuffix: rmIntSuffix, hide: []string{"invalid_grant"}},
		rmBoth("400-repeated-error", 400, repeatedErr, "", "", []string{rmPlant, rmValue, rmOther, "invalid_grant", "temporarily_unavailable"}),
		rmBoth("400-repeated-other", 400, repeatedOther, "", "", []string{rmPlant, rmValue, rmOther, "invalid_grant"}),
		rmBoth("400-not-utf8", 400, badUTF8, "", "", []string{"invalid_grant"}),
		rmBoth("400-surrogate", 400, surrogate, "", "", []string{"invalid_grant"}),
		rmBoth("201-repeated-error", 201, repeatedErr, "", "", []string{rmPlant, rmValue, rmOther, "invalid_grant", "temporarily_unavailable"}),
		{name: "200-text-plain-not-utf8", status: 200, ctype: "text/plain", token: badUTF8, intro: badUTF8,
			tokenSuffix: ctSuffix, introSuffix: ictSuffix, hide: []string{"invalid_grant"}, notUTF8Word: true},
		{name: "200-text-plain-not-json", status: 200, ctype: "text/plain", token: []byte("not json"), intro: []byte("not json"),
			tokenSuffix: ctSuffix, introSuffix: ictSuffix},
		// At 200 application/json the family order is not UTF-8, then an unpaired surrogate, then a repeated name.
		{name: "order-not-utf8", status: 200, ctype: "application/json",
			token:       rmNotUTF8(`{"access_token":"`+ictAdminToken+`","token_type":"Bearer","expires_in":300,"x":"`, `","zq9name":1,"zq9name":2}`),
			intro:       rmNotUTF8(`{"active":true,"x":"`, `","zq9name":1,"zq9name":2}`),
			tokenSuffix: rmNotUTF8Tok, introSuffix: rmNotUTF8Int, hide: hidePlant},
		{name: "order-surrogate", status: 200, ctype: "application/json",
			token: rmTok(`,"x":"\ud800","zq9name":1,"zq9name":2`), intro: rmIntro(`,"x":"\ud800","zq9name":1,"zq9name":2`),
			tokenSuffix: rmSurTok, introSuffix: rmSurInt, hide: hidePlant},
		{name: "deep-array", status: 200, ctype: "application/json",
			token: rmTok(`,"q":[[{"r":{"zq9name":[1],"zq9name":[2]}}]]`), intro: rmIntro(`,"q":[[{"r":{"zq9name":[1],"zq9name":[2]}}]]`),
			tokenSuffix: rmTokSuffix, introSuffix: rmIntSuffix, hide: hidePlant},
	}
}

// rmNotUTF8 splits a JSON text at a string value and puts bytes 0xC3 0x28 there, beside a repeated name in tail.
func rmNotUTF8(head, tail string) []byte {
	b := append([]byte(head), 0xC3, 0x28)
	return append(b, []byte(tail)...)
}

func rmControlCells() []rmCell {
	return []rmCell{
		{name: "different-objects", status: 200, ctype: "application/json", ok: true,
			token: rmTok(`,"p":{"a":1},"q":[{"a":2},{"a":3}]`), intro: rmIntro(`,"p":{"a":1},"q":[{"a":2},{"a":3}]`)},
		{name: "nested-same-name", status: 200, ctype: "application/json", ok: true,
			token: rmTok(`,"a":{"a":1}`), intro: rmIntro(`,"a":{"a":1}`)},
	}
}

type rmIDP struct {
	srv   *httptest.Server
	mu    sync.Mutex
	cell  rmCell
	admin atomic.Int32
}

func newRMIDP(t *testing.T) *rmIDP {
	t.Helper()
	p := &rmIDP{}
	p.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.Copy(io.Discard, r.Body)
		_ = r.Body.Close()
		if strings.Contains(r.URL.Path, "/admin/") {
			p.admin.Add(1)
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte("[]"))
			return
		}
		p.mu.Lock()
		cell := p.cell
		p.mu.Unlock()
		body := cell.token
		if strings.HasSuffix(r.URL.Path, "/token/introspect") {
			body = cell.intro
		}
		if cell.ctypes != nil {
			for _, v := range cell.ctypes {
				w.Header().Add("Content-Type", v)
			}
		} else {
			w.Header().Set("Content-Type", cell.ctype)
		}
		w.WriteHeader(cell.status)
		_, _ = w.Write(body)
	}))
	t.Cleanup(p.srv.Close)
	return p
}

func (p *rmIDP) set(cell rmCell) {
	p.mu.Lock()
	p.cell = cell
	p.mu.Unlock()
	p.admin.Store(0)
}

type rmLane struct {
	name  string
	intro bool
	admin bool
	run   func(context.Context, *Client) (string, error)
}

func rmLanes() []rmLane {
	return []rmLane{
		{name: "ClientCredentials", run: func(ctx context.Context, c *Client) (string, error) {
			ts, err := c.Auth.ClientCredentialsToken(ctx)
			if err != nil || ts == nil {
				return "", err
			}
			return ts.AccessToken, nil
		}},
		{name: "Refresh", run: func(ctx context.Context, c *Client) (string, error) {
			ts, err := c.Auth.Refresh(ctx, "rt")
			if err != nil || ts == nil {
				return "", err
			}
			return ts.AccessToken, nil
		}},
		{name: "ExchangeCode", run: func(ctx context.Context, c *Client) (string, error) {
			ts, err := c.Auth.ExchangeCode(ctx, "code", "https://app/cb", "verifier", "")
			if err != nil || ts == nil {
				return "", err
			}
			return ts.AccessToken, nil
		}},
		{name: "provider", run: func(ctx context.Context, c *Client) (string, error) {
			return NewClientCredentialsTokenProvider(c.Auth.ClientCredentialsToken, 30).Token(ctx)
		}},
		{name: "admin", admin: true, run: func(ctx context.Context, c *Client) (string, error) {
			a, err := c.Admin(ctx)
			if err != nil {
				return "", err
			}
			_, err = a.Users.Search(ctx, "", 0, 1)
			return "", err
		}},
		{name: "Introspect", intro: true, run: func(ctx context.Context, c *Client) (string, error) {
			res, err := c.Auth.Introspect(ctx, "tok")
			if err != nil || res == nil {
				return "", err
			}
			if !res.Active {
				return "inactive", nil
			}
			return "active", nil
		}},
	}
}

func rmRendering(err error) string {
	var b strings.Builder
	fmt.Fprintf(&b, "%v\n%+v\n%#v\n", err, err, err)
	var ae *AuthError
	if errors.As(err, &ae) {
		b.WriteString(ae.Msg)
		b.WriteByte('\n')
		b.WriteString(ae.OAuthError)
		b.WriteByte('\n')
		b.WriteString(ae.GoString())
		b.WriteByte('\n')
	}
	for e, i := errors.Unwrap(err), 0; e != nil && i < 8; e, i = errors.Unwrap(e), i+1 {
		fmt.Fprintf(&b, "%v\n%+v\n%#v\n", e, e, e)
	}
	return b.String()
}

func rmCheck(cell rmCell, lane rmLane, used string, err error, admin int) string {
	if cell.ok {
		if err != nil {
			return fmt.Sprintf("want success, got %T: %v", err, err)
		}
		if lane.admin {
			if admin != 1 {
				return fmt.Sprintf("admin requests = %d, want 1", admin)
			}
			return ""
		}
		if lane.intro {
			if used != "active" {
				return fmt.Sprintf("want active, got %q", used)
			}
			return ""
		}
		if used != ictAdminToken {
			return fmt.Sprintf("access token = %q", used)
		}
		return ""
	}
	if lane.admin && admin != 0 {
		return fmt.Sprintf("admin requests = %d, want 0", admin)
	}
	var te *TransportError
	if errors.As(err, &te) {
		return fmt.Sprintf("want *AuthError, got *TransportError: %v", err)
	}
	var ae *AuthError
	if !errors.As(err, &ae) {
		return fmt.Sprintf("want *AuthError, got %T: %v", err, err)
	}
	if ae.OAuthError != cell.oauth {
		if cell.oauth == "" {
			return fmt.Sprintf("OAuthError = %q, want empty", ae.OAuthError)
		}
		return fmt.Sprintf("OAuthError = %q, want %q", ae.OAuthError, cell.oauth)
	}
	suffix := cell.tokenSuffix
	if lane.intro {
		suffix = cell.introSuffix
	}
	if suffix != "" && !strings.HasSuffix(err.Error(), suffix) {
		return fmt.Sprintf("message %q does not end with %q", err.Error(), suffix)
	}
	text := rmRendering(err)
	if want := cell.piece[lane.name]; want != "" && !strings.Contains(text, want) {
		return fmt.Sprintf("rendering does not contain %q: %s", want, err.Error())
	}
	if cell.notUTF8Word && strings.Contains(text, "not valid UTF-8") {
		return "message uses the not-UTF-8 sentence: " + err.Error()
	}
	for _, hidden := range cell.hide {
		if hidden != "" && strings.Contains(text, hidden) {
			return "rendering contains " + hidden
		}
	}
	return ""
}

func runRepeatedMemberName(t *testing.T, cells []rmCell) {
	t.Helper()
	runRepeatedMemberNameOn(t, cells, rmLanes())
}

func runRepeatedMemberNameOn(t *testing.T, cells []rmCell, lanes []rmLane) {
	t.Helper()
	p := newRMIDP(t)
	var wrong []string
	for _, cell := range cells {
		for _, lane := range lanes {
			p.set(cell)
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			c, err := New(Config{ServerURL: p.srv.URL, Realm: "r", ClientID: "c", ClientSecret: "s"})
			if err != nil {
				cancel()
				t.Fatal(err)
			}
			used, err := lane.run(ctx, c)
			_ = c.Close()
			cancel()
			if w := rmCheck(cell, lane, used, err, int(p.admin.Load())); w != "" {
				wrong = append(wrong, cell.name+"/"+lane.name+": "+w)
			}
		}
	}
	if len(wrong) > 0 {
		t.Errorf("%d failed:\n%s", len(wrong), strings.Join(wrong, "\n"))
	}
}

func TestRepeatedMemberNameRefused(t *testing.T) {
	runRepeatedMemberName(t, rmRefusalCells())
}

// A leading BOM is the three bytes EF BB BF at byte 0. These cells pin what main already does: a 200
// application/json body is the lane's existing not-JSON refusal (a repeated name behind the BOM does not
// win), a 400 carries no OAuth code, a 200 text/plain ends with the Content-Type sentence, and invalid
// UTF-8 later still wins.
func TestLeadingBom(t *testing.T) {
	runRepeatedMemberName(t, rmLeadingBomCells())
}

func rmBOM(body []byte) []byte {
	return append([]byte{0xEF, 0xBB, 0xBF}, body...)
}

func rmLeadingBomPiece() map[string]string {
	return map[string]string{
		"ClientCredentials": "oauth2: cannot parse json",
		"Refresh":           "oauth2: cannot parse json",
		"ExchangeCode":      "oauth2: cannot parse json",
		"provider":          "oauth2: cannot parse json",
		"admin":             "unusable token response (body withheld)",
		"Introspect":        "introspection response parse failed",
	}
}

func rmLeadingBomCells() []rmCell {
	notRepeated := []string{"names a member more than once"}
	top := `,"zq9name":"zq9value","zq9name":"zq9other"`
	errBody := rmBOM([]byte(`{"error":"invalid_grant"}`))
	return []rmCell{
		{name: "leading_bom_l1_usable", status: 200, ctype: "application/json",
			token: rmBOM(rmTok("")), intro: rmBOM(rmIntro("")),
			hide: []string{ictAdminToken}, piece: rmLeadingBomPiece()},
		{name: "leading_bom_l2_repeated", status: 200, ctype: "application/json",
			token: rmBOM(rmTok(top)), intro: rmBOM(rmIntro(top)),
			hide: append([]string{rmPlant, rmValue, rmOther}, notRepeated...), piece: rmLeadingBomPiece()},
		rmBoth("leading_bom_l3_400_error", 400, errBody, "", "", []string{"invalid_grant"}),
		{name: "leading_bom_l4_text_plain", status: 200, ctype: "text/plain", token: errBody, intro: errBody,
			tokenSuffix: ctSuffix, introSuffix: ictSuffix, hide: []string{"invalid_grant"}, notUTF8Word: true},
		{name: "leading_bom_l5_invalid_utf8", status: 200, ctype: "application/json",
			token:       rmBOM(rmNotUTF8(`{"access_token":"`+ictAdminToken+`","token_type":"Bearer","expires_in":300,"x":"`, `"}`)),
			intro:       rmBOM(rmNotUTF8(`{"active":true,"x":"`, `"}`)),
			tokenSuffix: rmNotUTF8Tok, introSuffix: rmNotUTF8Int, hide: []string{rmPlant}},
	}
}

func TestRepeatedMemberNameControlsStillSucceed(t *testing.T) {
	runRepeatedMemberName(t, rmControlCells())
}

// jsonMedia trims only SP (0x20) and HTAB (0x09). VT, FF and NBSP stay part of the type.
func TestRepeatedMemberNameJsonMediaTrimsOnlySPAndHTAB(t *testing.T) {
	cases := []struct {
		ctype string
		want  bool
	}{
		{"application/json", true},
		{" application/json", true},
		{"\tapplication/json", true},
		{" \t application/json \t ", true},
		{"Application/JSON", true},
		{"application/json; charset=utf-8", true},
		{"application/json ", true},
		{"application/json\t", true},
		{"\vapplication/json", false},
		{"\fapplication/json", false},
		{"application/json\v", false},
		{"application/json\f", false},
		{"\u00a0application/json", false},
		{"application/json\u00a0", false},
		{"text/plain", false},
		{"", false},
	}
	for _, c := range cases {
		if got := jsonMedia(c.ctype); got != c.want {
			t.Errorf("jsonMedia(%q) = %v, want %v", c.ctype, got, c.want)
		}
	}
}

// The scanner compares names after unescaping and walks objects inside arrays. A body that is not one JSON value is
// not a repeated name. A number too big for float64 must not hide a later duplicate (Decoder.UseNumber).
func TestRepeatedMemberNameScanner(t *testing.T) {
	cases := []struct {
		body string
		want bool
	}{
		{`{"zq9name":1,"zq9name":2}`, true},
		{`{"p":{"zq9name":1,"zq9name":2}}`, true},
		{`{"q":[{"zq9name":1,"zq9name":2}]}`, true},
		{"{\"\\u007aq9name\":1,\"zq9name\":2}", true},
		{`{"p":{"a":1},"q":[{"a":2},{"a":3}]}`, false},
		{`{"a":{"a":1}}`, false},
		{`{"a":1}`, false},
		{`not json`, false},
		{`{}{}`, false},
		{`{"a":1}{"a":1}`, false},
		{`{"n":1e9999,"zq9name":1,"zq9name":2}`, true},
		{`[1,2,3]`, false},
		{``, false},
	}
	for _, c := range cases {
		if got := jsonRepeatedMember([]byte(c.body)); got != c.want {
			t.Errorf("jsonRepeatedMember(%q) = %v, want %v", c.body, got, c.want)
		}
	}
}

// Duplicate Content-Type field lines are one value: every line, in order, joined with ", "
// (RFC 9110 §5.3). A comma anywhere in that value — a second line, or one line that already
// holds a comma, including inside a quoted parameter — is not application/json. A usable
// body's OAuth error still counts before that label, at 200 and at 400. The nonce lane is
// only here: a control has no id_token, and the shared rmLanes must not grow.
func rmDuplicateContentTypeLanes() []rmLane {
	lanes := rmLanes()
	return append(lanes, rmLane{
		name: "ExchangeCodeNonce",
		run: func(ctx context.Context, c *Client) (string, error) {
			ts, err := c.Auth.ExchangeCode(ctx, "code", "https://app/cb", "verifier", "nonce-1")
			if err != nil || ts == nil {
				return "", err
			}
			return ts.AccessToken, nil
		},
	})
}

func rmDupRefused(name, ctype string, ctypes []string) rmCell {
	return rmCell{
		name: name, status: 200, ctype: ctype, ctypes: ctypes,
		token: rmTok(""), intro: rmIntro(""),
		tokenSuffix: ctSuffix, introSuffix: ictSuffix,
		hide: []string{ictAdminToken},
	}
}

func rmDuplicateContentTypeCells() []rmCell {
	errBody := []byte(`{"error":"invalid_grant"}`)
	lines := []string{"text/plain", "application/json"}
	return []rmCell{
		rmDupRefused("duplicate_content_type_d1", "", []string{"application/json", "application/json"}),
		rmDupRefused("duplicate_content_type_d2", "", []string{"application/json", "text/plain"}),
		rmDupRefused("duplicate_content_type_d3", "", []string{"text/plain", "application/json"}),
		rmDupRefused("duplicate_content_type_d4", "", []string{"application/json", "application/json; charset=utf-8"}),
		rmDupRefused("duplicate_content_type_d6", "application/json, text/plain", nil),
		rmDupRefused("duplicate_content_type_d7", "", []string{"application/json; charset=utf-8", "text/plain"}),
		rmDupRefused("duplicate_content_type_d8", "application/json; charset=utf-8, text/plain", nil),
		rmDupRefused("duplicate_content_type_d9", `application/json; x="a,b"`, nil),
		{name: "duplicate_content_type_400_invalid_grant", status: 400, ctypes: lines,
			token: errBody, intro: errBody, oauth: "invalid_grant"},
		{name: "duplicate_content_type_200_invalid_grant", status: 200, ctypes: lines,
			token: errBody, intro: errBody, oauth: "invalid_grant"},
	}
}

func TestDuplicateContentTypeRefused(t *testing.T) {
	runRepeatedMemberNameOn(t, rmDuplicateContentTypeCells(), rmDuplicateContentTypeLanes())
}

func rmDuplicateContentTypeControls() []rmCell {
	one := func(name, ctype string) rmCell {
		return rmCell{name: "duplicate_content_type_ok_" + name, status: 200, ctype: ctype, ok: true,
			token: rmTok(""), intro: rmIntro("")}
	}
	return []rmCell{
		one("application_json", "application/json"),
		one("charset", "application/json; charset=utf-8"),
		one("case", "Application/JSON"),
		one("spaces", " application/json "),
	}
}

func TestDuplicateContentTypeControlsStillSucceed(t *testing.T) {
	runRepeatedMemberName(t, rmDuplicateContentTypeControls())
}

// The comma is judged on the whole value, before the ';' cut. Quoted parameters are not special.
func TestDuplicateContentTypeJsonMedia(t *testing.T) {
	cases := []struct {
		ctype string
		want  bool
	}{
		{"application/json, application/json", false},
		{`application/json; x="a,b"`, false},
		{"application/json,", false},
		{"application/json", true},
		{"application/json; charset=utf-8", true},
		{"Application/JSON", true},
		{" application/json ", true},
	}
	for _, c := range cases {
		if got := jsonMedia(c.ctype); got != c.want {
			t.Errorf("jsonMedia(%q) = %v, want %v", c.ctype, got, c.want)
		}
	}
}

func TestDuplicateContentTypeValue(t *testing.T) {
	if got := contentTypeValue(http.Header{}); got != "" {
		t.Errorf("absent = %q, want empty", got)
	}
	one := http.Header{}
	one.Set("Content-Type", "application/json")
	if got := contentTypeValue(one); got != "application/json" {
		t.Errorf("one line = %q", got)
	}
	two := http.Header{}
	two.Add("Content-Type", "a")
	two.Add("Content-Type", "b")
	if got := contentTypeValue(two); got != "a, b" {
		t.Errorf("two lines = %q, want %q", got, "a, b")
	}
}

// A 0x00 byte makes a token or introspection body unusable. These cells pin the refusal the lane
// already gives: at 200 application/json, no token and no code; at 400, the same bytes of
// {"error":"invalid_grant"} carry no code.
func rmNulAfter(body []byte) []byte {
	out := make([]byte, len(body)+1)
	copy(out, body)
	return out
}

func rmNulInsideString(body []byte) []byte {
	i := strings.Index(string(body), `:"`)
	if i < 0 {
		panic("rmNulInsideString: no string value in " + string(body))
	}
	at := i + 2
	out := make([]byte, 0, len(body)+1)
	out = append(out, body[:at]...)
	out = append(out, 0)
	out = append(out, body[at:]...)
	return out
}

func rmUTF16(body []byte, le bool) []byte {
	out := make([]byte, len(body)*2)
	for i, c := range body {
		if le {
			out[i*2], out[i*2+1] = c, 0
		} else {
			out[i*2], out[i*2+1] = 0, c
		}
	}
	return out
}

func rmNulByteCells() []rmCell {
	tok := rmTok("")
	intro := rmIntro("")
	errJSON := []byte(`{"error":"invalid_grant"}`)
	introStr := rmIntro(`,"scope":"openid"`)
	kind := []struct {
		name                string
		tok, intro, errBody []byte
	}{
		{"after", rmNulAfter(tok), rmNulAfter(intro), rmNulAfter(errJSON)},
		{"inside", rmNulInsideString(tok), rmNulInsideString(introStr), rmNulInsideString(errJSON)},
		{"utf16le", rmUTF16(tok, true), rmUTF16(intro, true), rmUTF16(errJSON, true)},
		{"utf16be", rmUTF16(tok, false), rmUTF16(intro, false), rmUTF16(errJSON, false)},
	}
	cells := make([]rmCell, 0, len(kind)*2)
	for _, k := range kind {
		// A NUL body gets the same not-JSON refusal as a leading BOM.
		cells = append(cells, rmCell{
			name: "nul_byte_" + k.name + "_200", status: 200, ctype: "application/json",
			token: k.tok, intro: k.intro, hide: []string{ictAdminToken}, piece: rmLeadingBomPiece(),
		})
		cells = append(cells, rmCell{
			name: "nul_byte_" + k.name + "_400", status: 400, ctype: "application/json",
			token: k.errBody, intro: k.errBody, hide: []string{"invalid_grant"},
		})
	}
	return cells
}

func TestNulByte(t *testing.T) {
	runRepeatedMemberName(t, rmNulByteCells())
}
