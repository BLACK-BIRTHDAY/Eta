# 0007: Vertex Credential Pool Storage in `ProviderEntity.apiKey` and Active-Project URL Resolution

Status: accepted

## Decision

Store a Vertex AI endpoint's **Vertex Credential Pool** inside the existing `ProviderEntity.apiKey` column using a backwards-compatible encoding: a single service account remains a raw JSON object (`{...}`), while 2–32 service accounts are serialized as a JSON array (`[{...}, {...}]`). When constructing Vertex AI request URLs, always substitute the active credential's own `project_id` into `/projects/{project_id}` while preserving the endpoint's configured host/proxy, API version, and `location` (falling back to the credential's `location`/`region` or `global` when absent). Runtime **Vertex Credential Rotation** keeps the active credential pointer in main-process memory keyed by endpoint without writing to the database, while manual active selection in UI updates the in-memory pointer immediately and promotes that credential to index 0 on save.

## Considered Options

- **New Room column/table (`EtaDatabase` v27) + Backup v5**: Rejected to preserve ADR-0006 in-place `version = 26` upstream alignment and avoid backup schema and cross-process Hook/IPC wire churn.
- **`EncryptedProviderCredentialStorage` external store**: Rejected because plaintext backup export/import of provider configs and `AgentRuntimeRequestConfigResolver` non-OAuth IPC snapshots would break or require new cross-process credential resolution paths.
- **Keeping `baseUrl` `/projects/{p}` locked over credential `project_id`**: Rejected because real-world Vertex AI 429 quota rotation spans credentials across distinct GCP projects; hitting Project A's URL with Project B's OAuth token causes 403 or quota collision.

## Consequences

- Zero database migration, zero `EtaBackupDocument` schema bump, and automatic compatibility with `RemotePreferences` / `AgentRuntimeWire` Binder IPC (32-credential cap keeps serialized credentials ~75 KB, safely within the 768 KB parcel budget).
- Existing single-JSON Vertex AI endpoints and backups require no migration and remain downgrade-safe when only 1 credential is configured.
- All Vertex AI call sites (`GeminiGenerateContentProvider`, `ConfigurableWebBackends`, `RemoteModelFetcher`, provider validation/drafts) must parse `apiKey` through the shared Vertex Credential Pool parser rather than assuming a single JSON object.
