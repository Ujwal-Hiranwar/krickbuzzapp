CREATE TABLE IF NOT EXISTS balls (
  match_id text, seq bigint, cycle int, innings int, over_no int, ball_no int,
  batter text, bowler text, runs_batter int, runs_extras int, extras_type text,
  wicket boolean, is_legal boolean, runs int, wickets int, legal_balls int,
  target int, striker int, partner int, created_at timestamptz DEFAULT now(),
  PRIMARY KEY (match_id, seq)
);
CREATE TABLE IF NOT EXISTS users (
  id bigserial PRIMARY KEY, email text UNIQUE NOT NULL, name text NOT NULL,
  password_hash text NOT NULL, role text NOT NULL DEFAULT 'fan'
);
CREATE TABLE IF NOT EXISTS predictions (
  id bigserial PRIMARY KEY, user_id bigint NOT NULL REFERENCES users(id),
  cycle int NOT NULL, innings int NOT NULL, over_no int NOT NULL, bucket text NOT NULL,
  points int, created_at timestamptz DEFAULT now(),
  UNIQUE (user_id, cycle, innings, over_no)
);
CREATE TABLE IF NOT EXISTS commentary (ball_seq bigint PRIMARY KEY, text text NOT NULL, source text NOT NULL);
CREATE TABLE IF NOT EXISTS chat_messages (
  id bigserial PRIMARY KEY, user_id bigint NOT NULL REFERENCES users(id),
  text text NOT NULL, created_at timestamptz DEFAULT now()
);
CREATE TABLE IF NOT EXISTS sim_state (id int PRIMARY KEY, running boolean NOT NULL);
INSERT INTO sim_state VALUES (1, true) ON CONFLICT DO NOTHING;
