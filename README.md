# ggp-tiltyard

Continuous GGP match host, tournament manager, and interactive human-vs-AI play server powering `tiltyard.ggp.org`.

## Architecture

- **Backend:** Java 21 + Javalin 6.3.0 (`org.ggp.tiltyard.TiltyardServer`)
- **Frontend:** React 19 + Vite 6 + TypeScript (`ui/`), consuming the shared `@ggp/ui` package from `ggp-org/ggp-website`
- **Hosting:** Containerized on `eclipse-temurin:21-jre-noble` (Ubuntu 24.04 LTS), served behind a Firebase Hosting rewrite (`firebase.json`)
- **Security & Auth:** Match signing keypair loaded from Secret Manager (`GGP_SIGNING_SECRET`); user auth via Firebase Auth with admin access controlled exclusively via the `GGP_ADMIN_EMAILS` environment variable (defaults to empty)

## Local Development & Deployment

With sibling repositories (`ggp-appengine`, `ggp-website`, `ggp-base`) checked out alongside:

```bash
# Run tests
../ggp-appengine/tools/ggp test tiltyard

# Build UI + staged Java runtime
../ggp-appengine/tools/ggp build tiltyard

# Deploy
../ggp-appengine/tools/ggp deploy tiltyard
```

Key environment variables: `GOOGLE_CLOUD_PROJECT`, `GGP_SIGNING_SECRET`, `GGP_AVATARS_BUCKET`, `GGP_DATABASE_URL`, `GGP_MATCHES_URL`, `GGP_REPO_URL`, `GGP_ADMIN_EMAILS`, `GGP_FIREBASE_API_KEY`, `GGP_FIREBASE_AUTH_DOMAIN`, `GGP_FIREBASE_APP_ID`.

Legacy pre-modernization code is preserved at tag `legacy-gae-java7`.
