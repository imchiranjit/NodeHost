# GitHub account

Open **Settings → GitHub account** and provide a GitHub token. NodeHost queries the authenticated user over HTTPS, then stores the token encrypted and displays the account login. Replace or disconnect the account in the same screen. Disconnect removes local credentials. Revoke the token on GitHub if it is no longer needed.

Prefer a fine-grained personal access token scoped to the repositories you need. Public search and public clone can use anonymous access. Use Contents read access for private branches and cloning, and request write access only when you intend to push. Repository and organization policies can limit available operations. [GitHub personal access token guide](https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/managing-your-personal-access-tokens) · [GitHub branch permissions](https://docs.github.com/en/rest/branches/branches#list-branches)

The repository browser can browse accessible repositories, filter by visibility, search, and select a paginated branch or tag. Authentication for the Git operation is selected separately and bound to the selected repository. Rate-limit responses pause GitHub requests until the indicated cooldown. [GitHub API rate limits](https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api)

Optional repository creation is separate from project initialization and push. Its default visibility is private. The creation confirmation shows the account or organization, repository name and visibility, and creates an empty remote. Push requires its own confirmation. This implementation uses user-provided tokens, with no registered OAuth client or device authorization workflow. Live account-dependent actions require separately authorized test credentials.
