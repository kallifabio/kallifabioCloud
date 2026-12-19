package de.kallifabio.cloud.module.builtin.storage;

import de.kallifabio.cloud.master.security.ConfigAccessPolicy;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageSettingsTest {

    @Test
    void offUnlessConfigured() {
        StorageSettings settings = StorageSettings.read(new YamlConfiguration());
        assertFalse(settings.enabled());
        assertEquals(0, settings.autoPullMinutes());
    }

    @Test
    void readsTextValuesWrittenByTheConfigApi() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("CloudMaster.TemplateStorage.Type", "S3");
        config.set("CloudMaster.TemplateStorage.AutoPullMinutes", "15");
        config.set("CloudMaster.TemplateStorage.S3.Bucket", "b");
        config.set("CloudMaster.TemplateStorage.S3.AccessKey", "id");
        config.set("CloudMaster.TemplateStorage.S3.SecretKey", "very-secret");
        config.set("CloudMaster.TemplateStorage.S3.PathStyle", "false");
        config.set("CloudMaster.TemplateStorage.Sftp.Port", "2222");
        StorageSettings settings = StorageSettings.read(config);
        assertNull(settings.problem());
        assertEquals(15, settings.autoPullMinutes());
        assertEquals(2222, settings.sftp().port());
        assertFalse(settings.s3().pathStyle());
        assertFalse(settings.toString().contains("very-secret"));
        assertFalse(settings.target().contains("very-secret"));
    }

    @Test
    void secretsAreMaskedAndTheSectionIsOwnerOnly() {
        for (String key : new String[]{"S3.AccessKey", "S3.SecretKey", "Sftp.Password", "Sftp.PrivateKey"}) {
            assertTrue(ConfigAccessPolicy.isSecret("CloudMaster.TemplateStorage." + key), key);
        }
        for (String key : new String[]{"CloudMaster.TemplateStorage.S3.SecretKey", "CloudMaster.TemplateStorage.S3.Endpoint",
                "CloudMaster.TemplateStorage.Sftp.Host", "CloudMaster.TemplateStorage.Sftp.InsecureAcceptAnyHostKey",
                "CloudMaster.TemplateStorage.Type", "CloudMaster.TemplateStorage"}) {
            assertTrue(ConfigAccessPolicy.requiresOwnerToChange(key), key);
        }
    }
}
