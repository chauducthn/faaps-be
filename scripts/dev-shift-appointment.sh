#!/usr/bin/env bash
# Local-dev only: moves one appointment's time window relative to "now" so time-gated flows (chat window,
# student change lock, report-required, no-show, PENDING expiry) can be tested without waiting.
# It edits the docker-compose MySQL directly; the lifecycle scheduler (runs every ~60s) picks up the new times.
set -euo pipefail

usage() {
  cat <<'EOF'
Usage: faaps-be/scripts/dev-shift-appointment.sh <preset> [appointment-id|latest]

Presets (the appointment keeps its duration):
  soon          starts in 2 minutes  -> chat open (opens 5m before), student can no longer cancel/reschedule
  live          started 1 minute ago -> session in progress
  ended         ended 1 minute ago   -> ACCEPTED becomes AWAITING_REPORT on the next scheduler tick
  chat-expired  ended 16 minutes ago -> chat closed; a CHAT with no student message becomes NO_SHOW
  future        starts in 2 hours    -> back to a normal upcoming booking

The id defaults to "latest" (the most recently created appointment).
EOF
}

preset="${1:-}"
target="${2:-latest}"

case "$preset" in
  soon)         start_expr="NOW() + INTERVAL 2 MINUTE" ;;
  live)         start_expr="NOW() - INTERVAL 1 MINUTE" ;;
  ended)        start_expr="NOW() - INTERVAL 1 MINUTE - INTERVAL @dur MINUTE" ;;
  chat-expired) start_expr="NOW() - INTERVAL 16 MINUTE - INTERVAL @dur MINUTE" ;;
  future)       start_expr="NOW() + INTERVAL 2 HOUR" ;;
  -h|--help|"") usage; exit 0 ;;
  *) echo "Unknown preset: $preset" >&2; usage >&2; exit 2 ;;
esac

# Only a UUID or "latest" reaches the SQL, so the id cannot inject anything.
if [[ "$target" == "latest" ]]; then
  id_expr="(SELECT id FROM (SELECT id FROM advising_sessions ORDER BY created_at DESC LIMIT 1) AS newest)"
elif [[ "$target" =~ ^[0-9a-fA-F-]{36}$ ]]; then
  id_expr="'$target'"
else
  echo "Appointment id must be a UUID or 'latest'" >&2
  exit 2
fi

root="$(cd "$(dirname "$0")/../.." && pwd)"

sql="
SET time_zone = '+00:00';
SET @id = $id_expr;
SET @dur = (SELECT COALESCE(NULLIF(TIMESTAMPDIFF(MINUTE, scheduled_at, ended_at), 0), duration_minutes, 30)
            FROM advising_sessions WHERE id = @id);
UPDATE advising_sessions
   SET scheduled_at = $start_expr,
       ended_at = ($start_expr) + INTERVAL @dur MINUTE,
       reminder_sent_at = NULL,
       updated_at = CURRENT_TIMESTAMP
 WHERE id = @id;
SELECT id, status, consultation_mode, scheduled_at AS start_utc, ended_at AS end_utc, NOW() AS now_utc
  FROM advising_sessions WHERE id = @id;
"

# The password is read inside the container from its own environment, so it is never echoed here.
docker compose -f "$root/docker-compose.yml" exec -T mysql \
  sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql --table -u"$MYSQL_USER" "$MYSQL_DATABASE"' <<<"$sql"
