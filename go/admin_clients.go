package keycloak

import (
	"context"

	"github.com/Nerzal/gocloak/v13"
)

// ClientsResource manages clients. `id` is the internal UUID; `clientId` is the
// human-assigned identifier.
type ClientsResource struct{ a *AdminClient }

// Create creates a client and returns its internal id (UUID) — the one the answer's Location names, resolved against the
// request URL (the last path segment, in the clients collection), percent-decoded, or client.ID when that is set and not
// empty (Keycloak stores a sent id verbatim); "" when it names none.
func (r *ClientsResource) Create(ctx context.Context, client gocloak.Client) (string, error) {
	tok, err := r.a.writeToken(ctx, client)
	if err != nil {
		return "", err
	}
	sent := ""
	if client.ID != nil {
		sent = *client.ID
	}
	return created(ctx, r.a, sent, func(ctx context.Context) error {
		_, err := r.a.gc.CreateClient(ctx, tok, r.a.realmPath(), client)
		return err
	})
}

// Get returns a client by internal id (UUID); ErrNotFound if absent. The id is one path segment; "." and ".." are refused
// (pathSegment).
func (r *ClientsResource) Get(ctx context.Context, id string) (*gocloak.Client, error) {
	seg, tok, err := r.a.segmentToken(ctx, id)
	if err != nil {
		return nil, err
	}
	return call(ctx, r.a, adminObject, func(ctx context.Context) (*gocloak.Client, error) {
		return r.a.gc.GetClient(ctx, tok, r.a.realmPath(), seg)
	})
}

// FindByClientID finds clients by the human-assigned clientId (0..N).
func (r *ClientsResource) FindByClientID(ctx context.Context, clientID string) ([]*gocloak.Client, error) {
	tok, err := r.a.token(ctx)
	if err != nil {
		return nil, err
	}
	params := gocloak.GetClientsParams{ClientID: &clientID}
	return call(ctx, r.a, adminArray, func(ctx context.Context) ([]*gocloak.Client, error) {
		return r.a.gc.GetClients(ctx, tok, r.a.realmPath(), params)
	})
}

// Update updates the client identified by internal id. The body carries the segment sent, as in Users.Update.
func (r *ClientsResource) Update(ctx context.Context, id string, client gocloak.Client) error {
	client.ID = &id
	seg, tok, err := r.a.writeSegmentToken(ctx, id, client)
	if err != nil {
		return err
	}
	client.ID = &seg
	return run(ctx, r.a, func(ctx context.Context) error {
		return r.a.gc.UpdateClient(withoutBody(ctx), tok, r.a.realmPath(), client)
	})
}

// Delete removes a client by internal id.
func (r *ClientsResource) Delete(ctx context.Context, id string) error {
	seg, tok, err := r.a.segmentToken(ctx, id)
	if err != nil {
		return err
	}
	return run(ctx, r.a, func(ctx context.Context) error {
		return r.a.gc.DeleteClient(withoutBody(ctx), tok, r.a.realmPath(), seg)
	})
}
