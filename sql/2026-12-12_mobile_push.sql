-- Push notifications for the student mobile app. Safe to run more than once.
CREATE TABLE IF NOT EXISTS mobile_devices (
  id char(36) PRIMARY KEY,
  user_id char(36) NOT NULL,
  token text NOT NULL,
  token_hash char(64) NOT NULL UNIQUE,
  platform varchar(10) NOT NULL,
  created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT fk_mobile_devices_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS push_deliveries (
  notification_id char(36) PRIMARY KEY,
  sent_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT fk_push_deliveries_notification FOREIGN KEY (notification_id)
    REFERENCES notifications (id) ON DELETE CASCADE
);
