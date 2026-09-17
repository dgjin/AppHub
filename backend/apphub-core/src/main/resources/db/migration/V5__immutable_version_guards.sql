DELIMITER $$

CREATE TRIGGER bu_script_versions_immutable
BEFORE UPDATE ON script_versions
FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Immutable resource cannot be changed';
END$$

CREATE TRIGGER bd_script_versions_immutable
BEFORE DELETE ON script_versions
FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Immutable resource cannot be changed';
END$$

CREATE TRIGGER bu_config_versions_immutable
BEFORE UPDATE ON config_versions
FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Immutable resource cannot be changed';
END$$

CREATE TRIGGER bd_config_versions_immutable
BEFORE DELETE ON config_versions
FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Immutable resource cannot be changed';
END$$

CREATE TRIGGER bu_secret_versions_immutable
BEFORE UPDATE ON secret_versions
FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Immutable resource cannot be changed';
END$$

CREATE TRIGGER bd_secret_versions_immutable
BEFORE DELETE ON secret_versions
FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Immutable resource cannot be changed';
END$$

CREATE TRIGGER bu_config_version_secret_refs_immutable
BEFORE UPDATE ON config_version_secret_refs
FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Immutable resource cannot be changed';
END$$

CREATE TRIGGER bd_config_version_secret_refs_immutable
BEFORE DELETE ON config_version_secret_refs
FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Immutable resource cannot be changed';
END$$

CREATE TRIGGER bu_cleanup_plans_immutable
BEFORE UPDATE ON cleanup_plans
FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Immutable resource cannot be changed';
END$$

CREATE TRIGGER bd_cleanup_plans_immutable
BEFORE DELETE ON cleanup_plans
FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Immutable resource cannot be changed';
END$$

CREATE TRIGGER bu_cleanup_plan_items_immutable
BEFORE UPDATE ON cleanup_plan_items
FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Immutable resource cannot be changed';
END$$

CREATE TRIGGER bd_cleanup_plan_items_immutable
BEFORE DELETE ON cleanup_plan_items
FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Immutable resource cannot be changed';
END$$

CREATE TRIGGER bu_releases_verified_immutable
BEFORE UPDATE ON releases
FOR EACH ROW
BEGIN
    IF OLD.verified = b'1' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Verified release cannot be changed';
    END IF;
END$$

CREATE TRIGGER bd_releases_verified_immutable
BEFORE DELETE ON releases
FOR EACH ROW
BEGIN
    IF OLD.verified = b'1' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Verified release cannot be changed';
    END IF;
END$$

DELIMITER ;
