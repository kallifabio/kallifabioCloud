package de.kallifabio.cloud.module.builtin.storage;

import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Gegen einen eingebetteten Apache-MINA-SSHD auf 127.0.0.1. */
class SftpStoreTest {

    private static final String PASSWORD = "throwaway-password";

    @TempDir
    Path temp;

    private final List<String> passwordAttempts = new ArrayList<>();
    private SshServer server;
    private Path remoteRoot;
    private String fingerprint;
    private KeyPair clientKey;

    private static KeyPair rsa() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    @BeforeEach
    void start() throws Exception {
        remoteRoot = Files.createDirectories(temp.resolve("remote"));
        KeyPair hostKey = rsa();
        clientKey = rsa();
        fingerprint = KeyUtils.getFingerPrint(BuiltinDigests.sha256, hostKey.getPublic());
        server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(0);
        server.setKeyPairProvider(KeyPairProvider.wrap(hostKey));
        server.setPasswordAuthenticator((user, password, session) -> {
            passwordAttempts.add(password);
            return user.equals("cloud") && password.equals(PASSWORD);
        });
        server.setPublickeyAuthenticator((user, key, session) -> user.equals("cloud")
                && ((RSAPublicKey) key).getModulus().equals(((RSAPublicKey) clientKey.getPublic()).getModulus()));
        server.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        server.setFileSystemFactory(new VirtualFileSystemFactory(remoteRoot));
        server.start();
    }

    @AfterEach
    void stop() throws IOException {
        server.stop(true);
    }

    private StorageSettings.Sftp settings(String password, String privateKey, String hostFingerprint, boolean insecure) {
        return new StorageSettings.Sftp("127.0.0.1", server.getPort(), "cloud", password, privateKey,
                "cloud/templates", hostFingerprint, insecure);
    }

    @Test
    void roundTripIncludingOverwrite() throws IOException {
        Path first = temp.resolve("first");
        Path second = temp.resolve("second");
        Path file = first.resolve("templates/Lobby/plugins/x.jar");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "one");
        try (RemoteStore store = new SftpStore(settings(PASSWORD, "", fingerprint, false))) {
            assertEquals(List.of(), store.listTemplates());
            TemplateStorageSync source = new TemplateStorageSync(first);
            assertEquals("pushed", source.push(store, "sftp", "Lobby").get(0).status());
            Files.writeString(file, "two");
            assertEquals("pushed", source.push(store, "sftp", "Lobby").get(0).status()); // Manifest wird ersetzt
            assertEquals("unchanged", source.push(store, "sftp", "Lobby").get(0).status());
            assertEquals(List.of("Lobby"), store.listTemplates());
            try (Stream<Path> remote = Files.list(remoteRoot.resolve("cloud/templates/Lobby"))) {
                List<String> names = remote.map(path -> path.getFileName().toString()).toList();
                assertEquals(2, names.size(), names.toString()); // keine alten Zips oder Teildateien
            }

            TemplateStorageSync destination = new TemplateStorageSync(second);
            assertEquals("pulled", destination.pull(store, "sftp", "all").get(0).status());
            assertEquals("two", Files.readString(second.resolve("templates/Lobby/plugins/x.jar")));
            assertTrue(destination.pull(store, "sftp", "Missing").get(0).failed());
        }
    }

    @Test
    void wrongOrMissingFingerprintNeverSendsThePassword() {
        String wrong = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        IOException error = assertThrows(IOException.class,
                () -> new SftpStore(settings(PASSWORD, "", wrong, false)));
        assertTrue(error.getMessage().contains(fingerprint), error.getMessage());
        assertThrows(IOException.class, () -> new SftpStore(settings(PASSWORD, "", "", false)));
        // Der Opt-out gilt nicht, wenn trotzdem ein (falscher) Fingerabdruck gesetzt ist.
        assertThrows(IOException.class, () -> new SftpStore(settings(PASSWORD, "", wrong, true)));
        assertEquals(List.of(), passwordAttempts);
        StorageSettings unpinned = new StorageSettings("sftp", 0, null, settings(PASSWORD, "", "", false));
        assertTrue(unpinned.problem().contains("HostKeyFingerprint"));
    }

    @Test
    void optOutAcceptsAnyHostKey() throws IOException {
        try (RemoteStore store = new SftpStore(settings(PASSWORD, "", "", true))) {
            assertEquals(List.of(), store.listTemplates());
        }
    }

    @Test
    void privateKeyFromFileOrTextNeverSendsThePassphrase() throws Exception {
        ByteArrayOutputStream pem = new ByteArrayOutputStream();
        OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(clientKey, "test", null, pem);
        Path keyFile = temp.resolve("id_rsa");
        Files.write(keyFile, pem.toByteArray());
        for (String key : List.of(keyFile.toString(), pem.toString(StandardCharsets.US_ASCII))) {
            try (RemoteStore store = new SftpStore(settings("", key, fingerprint, false))) {
                assertFalse(store.exists("nothing"));
            }
        }
        assertEquals(List.of(), passwordAttempts);
    }
}
