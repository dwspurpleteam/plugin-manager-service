BEGIN;

CREATE TEMP TABLE fixtures ON COMMIT DROP AS
SELECT n, md5('load-' || n)::uuid AS id,
       'load-call-' || ((n - 1) / :per_call) AS call_id,
       'load-plugin-' || n AS plugin_id,
       'http://plugin-stub:8080/health/' || n AS url
FROM generate_series(1, :activations) AS n;

INSERT INTO plugin_activation (
    activation_id, call_id, plugin_id, requested_by, idempotency_key,
    resolved_registry_id, resolved_version, state, control_url
)
SELECT id, call_id, plugin_id, 'load-test', plugin_id, 'local', '1.0.0', 'ACTIVE', url
FROM fixtures;

INSERT INTO activation_route (
    route_id, activation_id, signal_dst, healthcheck_url, media_types, allowed_event_types, allowed_actions
)
SELECT id, id, url, url, ARRAY['AUDIO']::media_type[], ARRAY['participant.joined'], ARRAY['load.action']
FROM fixtures;

INSERT INTO activation_state_history (history_id, activation_id, revision, to_state)
SELECT id, id, 1, 'ACTIVE' FROM fixtures;

\if :health
INSERT INTO activation_work (activation_id, kind, requested_by, next_run_at)
SELECT id, 'HEALTHCHECK', 'load-test',
       clock_timestamp() + (30.0 * (n - 1) / :activations) * interval '1 second'
FROM fixtures;
\endif

\if :lifecycle
INSERT INTO manifest_version (version, schema)
SELECT 'load-test', jsonb_set(
    jsonb_set(schema, '{properties,manifest-version,const}', '"load-test"'),
    '{$defs,publicHttpsUrl,format}', '"uri"'
)
FROM manifest_version WHERE version = '1.1';
\endif

COMMIT;
