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

// Roles returns the client's roles (GET …/clients/{uuid}/roles) — all of them: the call has no page bounds, and Keycloak
// pages only when both are sent. id is the client's internal id (UUID), as in Get.
func (r *ClientsResource) Roles(ctx context.Context, id string) ([]*gocloak.Role, error) {
	seg, tok, err := r.a.segmentToken(ctx, id)
	if err != nil {
		return nil, err
	}
	return call(ctx, r.a, adminArray, func(ctx context.Context) ([]*gocloak.Role, error) {
		return r.a.gc.GetClientRoles(ctx, tok, r.a.realmPath(), seg, gocloak.GetRoleParams{})
	})
}

// GetRole returns a client role by name (GET …/clients/{uuid}/roles/{name}); ErrNotFound if absent. The client id and the
// name are one path segment each; "." and ".." are refused (pathSegment) — the client id first.
func (r *ClientsResource) GetRole(ctx context.Context, id, name string) (*gocloak.Role, error) {
	seg, nameSeg, tok, err := r.a.segmentsToken(ctx, id, name)
	if err != nil {
		return nil, err
	}
	return call(ctx, r.a, adminObject, func(ctx context.Context) (*gocloak.Role, error) {
		return r.a.gc.GetClientRole(ctx, tok, r.a.realmPath(), seg, nameSeg)
	})
}

// CreateRole creates a client role (POST …/clients/{uuid}/roles); ErrConflict if the client has one of that name.
func (r *ClientsResource) CreateRole(ctx context.Context, id string, role gocloak.Role) error {
	seg, tok, err := r.a.writeSegmentToken(ctx, id, role)
	if err != nil {
		return err
	}
	return run(ctx, r.a, func(ctx context.Context) error {
		_, err := r.a.gc.CreateClientRole(withoutBody(ctx), tok, r.a.realmPath(), seg, role)
		return err
	})
}

// UpdateRole replaces the client role addressed by its CURRENT name (PUT …/clients/{uuid}/roles/{currentName}); rename by
// giving the new name in role.Name.
//
// ⚠️ currentName is the **path** and role is the **body** — do not merge the two. gocloak's UpdateRole builds the path from
// role.Name, so a rename cannot be expressed with it; this is the SDK's own request (AdminClient.put), as Realms.Update is.
func (r *ClientsResource) UpdateRole(ctx context.Context, id, currentName string, role gocloak.Role) error {
	seg, nameSeg, tok, err := r.a.writeSegmentsToken(ctx, id, currentName, role)
	if err != nil {
		return err
	}
	return run(ctx, r.a, func(ctx context.Context) error {
		return r.a.put(ctx, tok, r.a.realmPath()+"/clients/"+seg+"/roles/"+nameSeg, role)
	})
}

// DeleteRole removes a client role by name (DELETE …/clients/{uuid}/roles/{name}); ids as in GetRole.
func (r *ClientsResource) DeleteRole(ctx context.Context, id, name string) error {
	seg, nameSeg, tok, err := r.a.segmentsToken(ctx, id, name)
	if err != nil {
		return err
	}
	return run(ctx, r.a, func(ctx context.Context) error {
		return r.a.gc.DeleteClientRole(withoutBody(ctx), tok, r.a.realmPath(), seg, nameSeg)
	})
}

// GetSecret returns the client's secret as a credential representation, the secret in its Value (GET
// …/clients/{uuid}/client-secret). A public client's has no Value (nil). ⚠️ The value is the secret in plain text — do not
// log or print it.
func (r *ClientsResource) GetSecret(ctx context.Context, id string) (*gocloak.CredentialRepresentation, error) {
	seg, tok, err := r.a.segmentToken(ctx, id)
	if err != nil {
		return nil, err
	}
	return call(ctx, r.a, adminObject, func(ctx context.Context) (*gocloak.CredentialRepresentation, error) {
		return r.a.gc.GetClientSecret(ctx, tok, r.a.realmPath(), seg)
	})
}

// RegenerateSecret makes Keycloak generate a new client secret and returns it, as GetSecret does (POST
// …/clients/{uuid}/client-secret, no body). ⚠️ The current secret stops working at once. On a public client it still creates
// a secret.
func (r *ClientsResource) RegenerateSecret(ctx context.Context, id string) (*gocloak.CredentialRepresentation, error) {
	seg, tok, err := r.a.segmentToken(ctx, id)
	if err != nil {
		return nil, err
	}
	return call(ctx, r.a, adminObject, func(ctx context.Context) (*gocloak.CredentialRepresentation, error) {
		return r.a.gc.RegenerateClientSecret(ctx, tok, r.a.realmPath(), seg)
	})
}
