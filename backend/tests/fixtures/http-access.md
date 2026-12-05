# HTTP access review

Every mounted method requires review when its handler or dependency tree changes. The credential column gives the minimum admission policy. Owner, device, epoch, operation and transfer checks inside handlers have separate behavioral tests. CORS preflight, redirects and method errors are middleware behavior.

| Method | Path | Credential | Handler and declared dependencies |
|---|---|---|---|
| GET | `/openapi.json` | public | `fastapi.applications.openapi` |
| HEAD | `/openapi.json` | public | `fastapi.applications.openapi` |
| GET | `/docs` | public | `fastapi.applications.swagger_ui_html` |
| HEAD | `/docs` | public | `fastapi.applications.swagger_ui_html` |
| GET | `/docs/oauth2-redirect` | public | `fastapi.applications.swagger_ui_redirect` |
| HEAD | `/docs/oauth2-redirect` | public | `fastapi.applications.swagger_ui_redirect` |
| GET | `/redoc` | public | `fastapi.applications.redoc_html` |
| HEAD | `/redoc` | public | `fastapi.applications.redoc_html` |
| POST | `/api/v1/auth/login` | password | `src.auth.router.login(check_account_input,get_session)` |
| POST | `/api/v1/auth/refresh` | refresh JWT | `src.auth.router.refresh_token(check_account_input,get_session)` |
| GET | `/api/v1/auth/users/me` | access JWT | `src.auth.router.get_current_user_info(check_account_input,get_current_user(OAuth2PasswordBearer,get_session))` |
| POST | `/api/v1/admin/users` | admin JWT | `src.admin.router.create_user(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| GET | `/api/v1/admin/users` | admin JWT | `src.admin.router.list_users(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| POST | `/api/v1/admin/users/{user_id}/reset-password` | admin JWT | `src.admin.router.reset_user_password(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| PUT | `/api/v1/admin/users/{user_id}/status` | admin JWT | `src.admin.router.update_user_status(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| POST | `/api/v1/admin/households` | admin JWT | `src.admin.router.create_household(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| GET | `/api/v1/admin/households` | admin JWT | `src.admin.router.list_households(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| PATCH | `/api/v1/admin/households/{household_id}` | admin JWT | `src.admin.router.update_household(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| PUT | `/api/v1/admin/households/{household_id}/members` | admin JWT | `src.admin.router.upsert_household_member(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| DELETE | `/api/v1/admin/households/{household_id}/members/{user_id}` | admin JWT | `src.admin.router.remove_household_member(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| GET | `/api/v1/admin/users/{user_id}/devices` | admin JWT | `src.admin.router.list_user_devices(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| POST | `/api/v1/admin/users/{user_id}/devices` | admin JWT | `src.admin.router.provision_user_device(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| POST | `/api/v1/admin/users/{user_id}/devices/{device_id}/make-primary` | admin JWT | `src.admin.router.admin_make_device_primary(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| PATCH | `/api/v1/admin/users/{user_id}/devices/{device_id}/editing` | admin JWT | `src.admin.router.admin_update_device_editing(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| DELETE | `/api/v1/admin/users/{user_id}/devices/{device_id}` | admin JWT | `src.admin.router.admin_revoke_device(check_account_input,get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| GET | `/api/v1/auth/tokens/targets` | access JWT | `src.tokens.targets.list_targets(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| POST | `/api/v1/auth/tokens/grants` | access JWT | `src.tokens.router.create_token(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| POST | `/api/v1/auth/tokens/observations` | append grant | `src.tokens.router.append(APIKeyHeader,get_session)` |
| GET | `/api/v1/auth/tokens` | access JWT | `src.tokens.router.list_tokens(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| DELETE | `/api/v1/auth/tokens/grants/{token_id}` | access JWT | `src.tokens.router.delete_token(get_current_user(OAuth2PasswordBearer,get_session),revocation_precondition,get_session)` |
| GET | `/api/v1/admin/users/{user_id}/tokens` | admin JWT | `src.tokens.admin_router.list_user_tokens(get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),get_session)` |
| DELETE | `/api/v1/admin/users/{user_id}/tokens/grants/{token_id}` | admin JWT | `src.tokens.admin_router.delete_user_token(get_admin_user(get_current_user(OAuth2PasswordBearer,get_session)),revocation_precondition,get_session)` |
| GET | `/api/v2/system/identity` | public | `src.v2.router.get_server_identity(get_session)` |
| POST | `/api/v2/devices/register` | access JWT | `src.v2.router.register_client_device(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| GET | `/api/v2/devices` | access JWT | `src.v2.router.list_client_devices(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| POST | `/api/v2/devices/{device_id}/make-primary` | access JWT | `src.v2.router.make_device_primary(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| PATCH | `/api/v2/devices/{device_id}/editing` | access JWT | `src.v2.router.update_device_editing(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| DELETE | `/api/v2/devices/{device_id}` | access JWT | `src.v2.router.revoke_client_device(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| POST | `/api/v2/sync/push` | access JWT | `src.v2.router.push_sync_operations(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| GET | `/api/v2/sync/changes` | access JWT | `src.v2.router.get_sync_changes(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| GET | `/api/v2/sync/bootstrap` | access JWT | `src.v2.router.get_sync_bootstrap(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| POST | `/api/v2/timers/commands` | access JWT | `src.v2.router.submit_timer_commands(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| GET | `/api/v2/timers/active` | access JWT | `src.v2.router.read_active_timer(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| GET | `/api/v2/timers/{session_id}` | access JWT | `src.v2.router.read_timer_status(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| POST | `/api/v2/timers/{session_id}/heartbeat` | access JWT | `src.v2.router.submit_timer_heartbeat(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| GET | `/api/v2/sync/rounds/recovery-preview` | access JWT | `src.v2.challenge_router.recovery_preview(_preview_user(get_session),get_session)` |
| POST | `/api/v2/sync/rounds/push` | access JWT | `src.v2.challenge_router.push(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| GET | `/api/v2/sync/rounds/bootstrap` | access JWT | `src.v2.challenge_router.full_snapshot(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| GET | `/api/v2/sync/rounds/changes` | access JWT | `src.v2.challenge_router.changes(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| POST | `/api/v2/timers/rounds/commands` | access JWT | `src.v2.challenge_router.commands(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| GET | `/api/v2/timers/rounds/active` | access JWT | `src.v2.challenge_router.active(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| GET | `/api/v2/timers/rounds/session/{session_id}` | access JWT | `src.v2.challenge_router.timer_status(get_current_user(OAuth2PasswordBearer,get_session),get_session)` |
| PUT | `/api/v2/appearance/assets/{asset_id}` | access JWT | `src.v2.asset_router.put_asset(HTTPBearer,get_session,actor(get_session))` |
| GET | `/api/v2/appearance/assets/{asset_id}` | access JWT | `src.v2.asset_router.get_asset(HTTPBearer,context,get_session,actor(get_session))` |
| PUT | `/api/v2/appearance/packs/{pack_id}/versions/{revision}` | access JWT | `src.v2.asset_router.put_pack(HTTPBearer,get_session,actor(get_session))` |
| GET | `/api/v2/appearance/packs/{pack_id}/versions/{revision}` | access JWT | `src.v2.asset_router.get_pack(HTTPBearer,context,get_session,actor(get_session))` |
| GET | `/api/v2/appearance/default-pack` | access JWT | `src.v2.asset_router.get_default_pack(HTTPBearer,context,get_session,actor(get_session))` |
| PUT | `/api/v2/appearance/default-pack` | access JWT | `src.v2.asset_router.put_default_pack(HTTPBearer,get_session,actor(get_session))` |
| GET | `/api/v2/appearance/quota` | access JWT | `src.v2.asset_router.get_quota(HTTPBearer,context,get_session,actor(get_session))` |
| GET | `/api/v2/appearance/catalog` | access JWT | `src.v2.asset_router.get_catalog(HTTPBearer,context,get_session,actor(get_session))` |
| PUT | `/api/v2/appearance/assets/{asset_id}/content/{variant}` | access JWT | `src.v2.asset_router.put_content(HTTPBearer,context)` |
| GET | `/api/v2/appearance/assets/{asset_id}/content/{variant}` | access JWT | `src.v2.asset_router.get_content(HTTPBearer,context)` |
| GET | `/health` | public | `src.main.health_check(get_session)` |
| GET | `/` | public | `src.main.root` |
