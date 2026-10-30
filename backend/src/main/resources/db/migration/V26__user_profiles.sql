-- What people see of each other (docs/REDESIGN.md, C1): a customer's verified phone number and the name they choose, an
-- operator's username. `users` itself never changes (V19), so this is kept beside it.
--
-- phone_number and username are copied from the person's latest token: Keycloak verified the number (phone-otp) and owns
-- the username. display_name is the only field a person sets, through PATCH /v1/me.

CREATE TABLE user_profiles (
    user_id      uuid PRIMARY KEY REFERENCES users (id),
    phone_number text CHECK (phone_number ~ '^\+[1-9][0-9]{7,14}$'),
    username     text CHECK (length(username) BETWEEN 1 AND 255),
    display_name text CHECK (length(display_name) BETWEEN 1 AND 40 AND display_name = btrim(display_name)),
    updated_at   timestamptz NOT NULL DEFAULT now()
);

CREATE TRIGGER user_profiles_no_delete
    BEFORE DELETE ON user_profiles
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER user_profiles_no_truncate
    BEFORE TRUNCATE ON user_profiles
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
