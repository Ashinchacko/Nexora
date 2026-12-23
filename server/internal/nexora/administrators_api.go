package nexora

import (
	"context"
	"database/sql"
	"errors"
	"mime"
	"net/http"
	"strconv"
)

type administratorAction struct {
	AccountID int64  `json:"account_id"`
	DeviceID  string `json:"device_id,omitempty"`
	Password  string `json:"password"`
}

func (a *api) administratorRoutes(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/auth/enroll", a.enrollAdministrator)
	mux.HandleFunc("GET /api/v1/admin/accounts", a.authenticated(func(w http.ResponseWriter, r *http.Request, actor administrator, _ []byte) {
		result, err := a.store.administratorAccounts(r.Context(), a.now(), actor)
		if err != nil {
			apiError(w, http.StatusInternalServerError, "server_error")
			return
		}
		reply(w, http.StatusOK, map[string]any{"administrators": result, "current_id": actor.ID})
	}))
	mux.HandleFunc("POST /api/v1/admin/remove", a.administratorMutation(false))
	mux.HandleFunc("POST /api/v1/admin/revoke-device", a.administratorMutation(true))
}

func decodeAdministratorAction(w http.ResponseWriter, r *http.Request, input any) bool {
	mediaType, _, _ := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if mediaType != "application/json" {
		apiError(w, http.StatusUnsupportedMediaType, "expected_json")
		return false
	}
	if err := DecodeJSON(http.MaxBytesReader(w, r.Body, 4096), input); err != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) {
			apiError(w, http.StatusRequestEntityTooLarge, "request_too_large")
		} else {
			apiError(w, http.StatusBadRequest, "invalid_request")
		}
		return false
	}
	return true
}

func (a *api) allowAdministratorHash(w http.ResponseWriter, r *http.Request) bool {
	if !a.allowLogin(r.RemoteAddr) {
		w.Header().Set("Retry-After", "60")
		apiError(w, http.StatusTooManyRequests, "login_rate_limited")
		return false
	}
	select {
	case a.hashing <- struct{}{}:
		return true
	default:
		w.Header().Set("Retry-After", "2")
		apiError(w, http.StatusTooManyRequests, "login_rate_limited")
		return false
	}
}

func (a *api) enrollAdministrator(w http.ResponseWriter, r *http.Request) {
	var input enrollmentRequest
	if !decodeAdministratorAction(w, r, &input) || !a.allowAdministratorHash(w, r) {
		return
	}
	defer func() { <-a.hashing }()
	account, token, err := a.store.redeemInvitation(r.Context(), input, a.now())
	switch {
	case errors.Is(err, errEnrollmentInput):
		apiError(w, http.StatusBadRequest, "invalid_request")
	case errors.Is(err, errInvitationInvalid):
		apiError(w, http.StatusForbidden, "invitation_invalid")
	case err != nil:
		apiError(w, http.StatusInternalServerError, "server_error")
	default:
		reply(w, http.StatusOK, struct {
			administrator
			Token string `json:"token"`
		}{account, token})
	}
}

func (a *api) administratorMutation(device bool) http.HandlerFunc {
	return a.authenticated(func(w http.ResponseWriter, r *http.Request, actor administrator, digest []byte) {
		var input administratorAction
		if !decodeAdministratorAction(w, r, &input) {
			return
		}
		_, validDeviceID := tokenBytes(input.DeviceID)
		if input.AccountID == 0 || device && (input.AccountID < 0 || !validDeviceID) ||
			!device && input.DeviceID != "" || !validPasswordInput(input.Password) {
			apiError(w, http.StatusBadRequest, "invalid_request")
			return
		}
		if !a.allowAdministratorHash(w, r) {
			return
		}
		defer func() { <-a.hashing }()
		ctx := r.Context()
		verified, err := a.store.checkPassword(ctx, actor.Username, input.Password)
		if errors.Is(err, errInvalidCredentials) || err == nil && actor.ID != verified.ID {
			apiError(w, http.StatusForbidden, "invalid_credentials")
			return
		}
		if err == nil {
			err = func() error {
				tx, err := a.store.db.BeginTx(ctx, nil)
				if err != nil {
					return err
				}
				defer tx.Rollback()
				var active int64
				now := a.now()
				if err := tx.QueryRowContext(ctx, `SELECT administrator_id FROM sessions
					WHERE digest=? AND administrator_id=? AND expires_at>?`, digest, actor.ID, now.Unix()).Scan(&active); err != nil {
					return err
				}
				if device {
					err = revokeAdminDevice(ctx, tx, input.AccountID, input.DeviceID, actor.Username, now)
				} else {
					err = removeAdministrator(ctx, tx, input.AccountID, actor.Username, now)
				}
				if err != nil {
					return err
				}
				return tx.Commit()
			}()
		}
		switch {
		case errors.Is(err, sql.ErrNoRows):
			apiError(w, http.StatusUnauthorized, "invalid_session")
		case errors.Is(err, ErrAdministratorNotFound):
			apiError(w, http.StatusNotFound, "account_not_found")
		case errors.Is(err, errDeviceNotFound):
			apiError(w, http.StatusNotFound, "device_not_found")
		case errors.Is(err, ErrLastAdministrator):
			apiError(w, http.StatusConflict, "last_administrator")
		case err != nil:
			apiError(w, http.StatusInternalServerError, "server_error")
		default:
			reply(w, http.StatusOK, map[string]bool{"ok": true})
		}
	})
}

func (a *api) adminLoginLimited(ctx context.Context) {
	if a.store == nil {
		return
	}
	now := a.now().Unix()
	_ = a.store.AddNotification(ctx, NotificationInput{
		Category: "security", Severity: "warning", Title: "Repeated authentication attempts",
		Description: "Nexora limited repeated authentication attempts.",
		Route:       "Administration", Key: "auth-rate-limit:" + strconv.FormatInt(now/900, 10),
	})
}
