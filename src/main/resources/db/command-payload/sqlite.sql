CREATE TRIGGER IF NOT EXISTS command_full_payload_inserted
AFTER INSERT ON command_full_payloads
BEGIN
    UPDATE command_payload_budget SET used_bytes = used_bytes + NEW.payload_bytes WHERE id = 1;
END
@@
CREATE TRIGGER IF NOT EXISTS command_full_payload_removed
AFTER DELETE ON command_full_payloads
BEGIN
    UPDATE command_payload_budget SET used_bytes = used_bytes - OLD.payload_bytes WHERE id = 1;
END
@@
