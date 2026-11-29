# Passkeys

Shipyard supports passkeys as an **optional** way to sign in to the administrator account. Password sign-in remains available, whether passkeys are enabled or not. Passkeys are disabled by default and are enabled by server configuration.

## How passkeys work

A passkey is a public-key credential managed by a device or credential provider. During enrollment, the browser asks the authenticator to create a key pair. The private key stays with the authenticator; Shipyard stores the credential's public key and metadata in its SQLite database. Depending on the provider, a passkey may sync between a user's devices, or it may be kept on one device or security key.

When signing in, Shipyard issues a fresh, short-lived challenge. The authenticator verifies the user (for example, with a fingerprint, face scan, or device PIN) and signs the challenge. Shipyard verifies the response, its signature counter, the configured relying-party (RP) ID, and the exact browser origin before creating a normal Shipyard session. A ceremony challenge expires after five minutes and can be used only once.

Passkeys are scoped to the RP ID. Choose it carefully and keep it stable: changing it later makes existing passkeys unusable. Origins must be HTTPS, except for `localhost` development.

## Enable passkeys

Configure both environment variables on the Shipyard server. For example, if administrators open Shipyard at `https://shipyard.example.com`:

```dotenv
SHIPYARD_HTTPS=true
SHIPYARD_PLATFORM_DOMAIN=shipyard.example.com
SHIPYARD_PASSKEY_RP_ID=shipyard.example.com
SHIPYARD_PASSKEY_ORIGINS=https://shipyard.example.com
```

- **`SHIPYARD_PASSKEY_RP_ID`** is a hostname only: no scheme, port, or path.
- **`SHIPYARD_PASSKEY_ORIGINS`** is a comma-separated list of exact browser origins. Include the scheme and any non-default port; do not include a path or wildcard. Each origin's host must be the RP ID or one of its subdomains. For example, if the RP ID is `example.com`, `https://shipyard.example.com` is an allowed origin.
- Use only origins where users actually open the Shipyard UI. Different schemes and ports are different origins. For multiple hostnames under one RP ID, comma-separate the exact origins, for example `SHIPYARD_PASSKEY_RP_ID=example.com` and `SHIPYARD_PASSKEY_ORIGINS=https://shipyard.example.com,https://admin.example.com`.
- Both variables must be set together. Leaving both blank keeps passkeys disabled; setting only one is a configuration error.

For local development, the browser-facing URL can use localhost, for example:

```dotenv
SHIPYARD_PASSKEY_RP_ID=localhost
SHIPYARD_PASSKEY_ORIGINS=http://localhost:8080
```

`localhost` is the only HTTP exception; use HTTPS for any other hostname. Ensure your TLS proxy or Caddy setup serves the configured origin and that the browser can reach Shipyard there. After editing `.env`, apply the updated Compose configuration:

```bash
docker compose up -d shipyard
```

The passkey controls appear after Shipyard restarts. The login screen displays passkey sign-in when the browser supports WebAuthn and the site is in a secure context.

## Enroll and manage passkeys

1. Sign in using the existing administrator password.
2. Open **Settings → Passkeys**.
3. Optionally name the passkey (for example, “Work laptop”), then choose **Add passkey**.
4. Complete the browser or authenticator prompt. User verification is required; the authenticator may ask for a fingerprint, face scan, PIN, or security-key touch.
5. To add another device or recovery credential, repeat the enrollment from that device. Passkeys may sync automatically if the selected provider supports it.
6. To remove one, select **Remove** beside it and confirm.

The Settings list shows when each passkey was added and, after a successful use, when it was last used. Removing a passkey does not change the password or other enrolled passkeys.

## Sign in

On the Shipyard login screen, choose **Sign in with a passkey**. You may enter a username first to limit the prompt to that account, or leave it blank to use a discoverable passkey and choose the account in the authenticator prompt. The usual password form remains available as a fallback.

A passkey cannot be used from a different RP ID or an origin not listed in `SHIPYARD_PASSKEY_ORIGINS`. If the browser does not offer passkey controls, check that both server variables are set, the browser is on the configured HTTPS origin (or localhost), and the browser or device supports WebAuthn.

## Recovery and backups

Keep the administrator password available as a recovery method, and consider enrolling more than one passkey. If a device is lost, sign in with the password from a trusted device and remove the lost passkey in **Settings**. Back up Shipyard's data directory as usual: its SQLite database contains the registered public credentials and passkey metadata. Backing up Shipyard does not back up the authenticators' private keys.
