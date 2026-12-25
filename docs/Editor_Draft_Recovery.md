# Draft recovery

Autosave to source is off by default. The editor writes a private draft about 450 milliseconds after a change and also attempts to flush drafts as the app goes into the background or the editor closes. A draft stores the original revision and unsaved UTF-8 text. Session state stores open tabs, recent files, cursor and scroll positions, and editor preferences.

A recovered draft is labeled when its tab opens. Save to commit it. Use **Discard draft** to delete it and open the current disk file. Closing a dirty tab asks before discarding it. If the source changed meanwhile, compare against disk or save the draft as a new file. The original revision carries across Activity recreation and process death. A crash before the debounce or successful background write can lose the latest keystrokes.

Draft storage is in the app-private project recovery directory and is excluded from source export and Android backups. Drafts, source and their recovery copies can contain plaintext. Draft limits are 2 MiB of UTF-8 source per file, at most 32 draft records and up to 32 MiB on disk per project. Save or discard old drafts if the app reaches the limit. Enabling source autosave commits normal editable files; recovered drafts and dependency manifests still require manual save. Draft writes alone never trigger a server restart.
