CREATE INDEX cloud_session_owner_state ON cloud_sessions (team_id, owner_id, `state`, created_at);
CREATE INDEX cloud_session_team_state ON cloud_sessions (team_id, `state`, created_at);