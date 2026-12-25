# Environment security

Each project has named profiles with one active selection. Profiles take effect on the next server launch. Values marked secret are encrypted with Android Keystore-backed AES-GCM. Each record has its own IV and authenticates its profile ID and key as associated data. Tunnel credentials use a separate Keystore alias. The Room migration encrypts every legacy environment value into the default profile because older versions had no secret classification.

Ordinary project and profile responses omit decrypted secret values. Use **Reveal secret** to show a value or **Copy secret** to place it on Android’s clipboard with the sensitive flag. Android and other clipboard access rules apply after a copy. A missing Keystore key requires the value to be re-entered. Unlock the device before retrying an unavailable key. There is no export path for the encryption key.

The .env importer accepts literal one-line assignments, an optional `export` prefix, single or double quotes around a value, and simple comments. It never expands variables, runs commands, or imports a shell script as executable code. The Environment screen imports the values as secrets. Export produces JSON containing public values only. Source ZIPs omit application configuration, `.env*` files, dependencies and symlinks. Project code and other project files can still contain credentials. Android cloud backup and device transfer explicitly exclude app databases, files and preferences.

The log collector redacts known injected values and multi-line fragments, bounds line size and omits oversized lines. Values transformed, encoded or written elsewhere by a project can escape this redaction. Keep credentials out of arguments, application output and public responses. Lifecycle and history records retain reasons and process metadata.

Projects run under the same Android UID and have access to other app-private files. Keystore encryption protects stored records. It does not provide tenant isolation against a trusted project at runtime or other code running with the app’s privileges.

[Android Keystore key generation](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec)
