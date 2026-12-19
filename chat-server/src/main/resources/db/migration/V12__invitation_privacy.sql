ALTER TABLE user_profiles ADD COLUMN allow_calls BOOLEAN NOT NULL DEFAULT true;
ALTER TABLE user_profiles ADD COLUMN allow_group_add BOOLEAN NOT NULL DEFAULT true;
