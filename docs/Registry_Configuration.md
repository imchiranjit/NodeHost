# Registry configuration

The application fallback is `https://registry.npmjs.org/`. Registry settings can store an application-wide default, per-project override and scope-specific routes such as `@example`. Project routes take precedence over application routes for the matching scope. Unmatched scopes use the effective default. Reset a project override to inherit the application route again.

Only HTTPS URLs with a hostname and optional port and path prefix are accepted. Embedded credentials, queries, fragments and ambiguous path segments are rejected. Standard CA and hostname verification remain active. Redirected package or registry endpoints require a direct supported HTTPS route. Some registries require a separate CDN route or do not expose npm’s search, ping or audit endpoints. Test the effective route from the project’s settings.

Imported `.npmrc` files are detected. Active imported settings block package commands until removed through Files. Recreate approved registry routes in NodeHost. Comments-only files are allowed. The app does not interpret imported credentials, TLS overrides, lifecycle flags or proxy options. Ordinary exports omit `.npmrc` alongside other potentially sensitive source files.

Private tokens are configured at the project level for an effective custom registry. Application registry settings can be shared, while credentials remain project-specific. See [Registry credential security](Registry_Credential_Security.md).
