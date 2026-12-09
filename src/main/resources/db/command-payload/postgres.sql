CREATE OR REPLACE FUNCTION command_full_payload_meter() RETURNS trigger
LANGUAGE plpgsql SET search_path FROM CURRENT AS $meter$
BEGIN
    IF TG_OP = 'INSERT' THEN
        UPDATE command_payload_budget SET used_bytes = used_bytes + NEW.payload_bytes WHERE id = 1;
    ELSE
        UPDATE command_payload_budget SET used_bytes = used_bytes - OLD.payload_bytes WHERE id = 1;
    END IF;
    RETURN NULL;
END;
$meter$
@@
CREATE OR REPLACE TRIGGER command_full_payload_meter_changes
AFTER INSERT OR DELETE ON command_full_payloads
FOR EACH ROW EXECUTE FUNCTION command_full_payload_meter()
@@
