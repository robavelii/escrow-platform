-- Kill switch for Verify.ET reference verification. Off until an operator turns it on, which needs a second operator's
-- approval like every move away from a flag's safe value; turning it off again is one person's call.

INSERT INTO system_flags (key, enabled, safe_value, reason, updated_by) VALUES
    ('verify_et_enabled', false, false, 'initial', 'system:migration');
