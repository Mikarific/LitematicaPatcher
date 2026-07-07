package com.mikarific.litematicapatcher;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.*;
import java.awt.*;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

public class LitematicaPatcher implements PreLaunchEntrypoint {
    private static final HttpClient client = HttpClient.newHttpClient();

    public static final Logger LOGGER = LoggerFactory.getLogger("litematicapatcher");

    private String getVersion() {
        return FabricLoader.getInstance()
                .getModContainer("litematicapatcher")
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElse("1.0.0");
    }

    @Override
    public void onPreLaunch() {
        boolean updated = true;

        try {
            updated &= replaceMod("malilib", "malilib");
        } catch (Exception e) {
            LOGGER.error("Failed updating malilib", e);
        }

        try {
            updated &= replaceMod("litematica", "litematica");
        } catch (Exception e) {
            LOGGER.error("Failed updating litematica", e);
        }

        if (updated) {
            LOGGER.info("All mod updates completed, restarting Minecraft...");

            if (!GraphicsEnvironment.isHeadless()) {
                JOptionPane.showMessageDialog(
                        null,
                        "Litematica has been updated to the latest version.\n\nPlease restart Minecraft.\n\n- Mikarific",
                        "LitematicaPatcher",
                        JOptionPane.INFORMATION_MESSAGE
                );
            }

            uninstall();
            System.exit(0);
        }
    }

    private record ModVersion(Version version, URI downloadUrl, String filename, String sha512) {}

    private boolean verifyHash(Path file, String expectedHash) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-512");

            try (InputStream in = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;

                while ((read = in.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }

            String actualHash = HexFormat.of().formatHex(digest.digest());
            return actualHash.equalsIgnoreCase(expectedHash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    private boolean replaceMod(String id, String slug) {
        Optional<ModContainer> modContainer = FabricLoader.getInstance().getModContainer(id);
        if (modContainer.isEmpty()) return true;

        ModContainer mod = modContainer.get();
        ModVersion latest = getNewestVersionOfMod(slug);
        if (latest == null) return false;
        if (mod.getMetadata().getVersion().compareTo(latest.version) >= 0) return true;

        Optional<Path> firstJar = mod.getOrigin().getPaths().stream()
                .filter(path -> path.getFileName().toString().endsWith(".jar"))
                .findFirst();
        if (firstJar.isEmpty()) return false;
        Path oldMod = firstJar.get();
        Path downloaded = null;

        try {
            downloaded = downloadMod(latest.downloadUrl());

            if (!Files.isRegularFile(downloaded) || Files.size(downloaded) == 0) {
                throw new IOException("Downloaded file does not exist: " + downloaded);
            }

            if (!verifyHash(downloaded, latest.sha512())) {
                throw new IOException("Downloaded file hash does not match");
            }

            Path newMod = oldMod.resolveSibling(latest.filename());

            try {
                Files.move(downloaded, newMod, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                Files.deleteIfExists(oldMod);
            } catch (AtomicMoveNotSupportedException amnse) {
                Path backup = oldMod.resolveSibling(oldMod.getFileName() + "." + UUID.randomUUID() + ".backup");
                try {
                    Files.move(oldMod, backup, StandardCopyOption.REPLACE_EXISTING);
                    try {
                        Files.move(downloaded, newMod, StandardCopyOption.REPLACE_EXISTING);
                        Files.deleteIfExists(backup);
                    } catch (IOException ioe) {
                        try {
                            Files.move(backup, oldMod, StandardCopyOption.REPLACE_EXISTING);
                        } catch (IOException restoreException) {
                            ioe.addSuppressed(restoreException);
                        }
                        throw ioe;
                    }
                } catch (IOException ioe) {
                    Files.deleteIfExists(downloaded);
                    throw ioe;
                }
            }
            LOGGER.info("Updated {} from {} to {}", id, mod.getMetadata().getVersion().getFriendlyString(), latest.version());
            return true;
        } catch (IOException | InterruptedException e) {
            LOGGER.error("Failed to update {}", id, e);
            if (downloaded != null) {
                try {
                    Files.deleteIfExists(downloaded);
                } catch (IOException ignored) {}
            }
            return false;
        }
    }

    private ModVersion getNewestVersionOfMod(String modName) {
        String minecraftVersion = FabricLoader.getInstance()
                .getModContainer("minecraft")
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElseThrow();

        URI url = URI.create(
                "https://api.modrinth.com/v2/project/" + modName +
                "/version?loaders=[%22fabric%22]" +
                "&game_versions=[%22" + minecraftVersion + "%22]"
        );

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(url)
                    .header("User-Agent", "mikarific/litematicapatcher/" + getVersion())
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return null;

            JsonArray versions = JsonParser.parseString(response.body()).getAsJsonArray();
            if (!versions.isEmpty()) {
                JsonObject latestVersion = versions.get(0).getAsJsonObject();
                JsonArray files = latestVersion.get("files").getAsJsonArray();
                if (!files.isEmpty()) {
                    Version version;
                    try {
                        version = Version.parse(latestVersion.get("version_number").getAsString());
                    } catch (VersionParsingException e) {
                        throw new RuntimeException(e);
                    }
                    JsonObject file = files.asList().stream()
                            .map(JsonElement::getAsJsonObject)
                            .filter(f -> f.get("primary").getAsBoolean())
                            .findFirst()
                            .orElse(files.get(0).getAsJsonObject());
                    URI uri = URI.create(file.get("url").getAsString());
                    String filename = file.get("filename").getAsString();
                    String sha512 = file.getAsJsonObject("hashes").get("sha512").getAsString();
                    return new ModVersion(version, uri, filename, sha512);
                }
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to query Modrinth", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    private Path downloadMod(URI url) throws IOException, InterruptedException {
        Path modsFolder = FabricLoader.getInstance().getGameDir().resolve("mods");
        Files.createDirectories(modsFolder);

        Path output = Files.createTempFile(modsFolder, "litematicapatcher-", ".tmp");

        HttpRequest request = HttpRequest.newBuilder()
                .uri(url)
                .header("User-Agent", "mikarific/litematicapatcher/" + getVersion())
                .GET()
                .build();
        HttpResponse<Path> response = client.send(request, HttpResponse.BodyHandlers.ofFile(output));

        if (response.statusCode() != 200) {
            Files.deleteIfExists(output);
            throw new IOException("Download failed: HTTP " + response.statusCode());
        }

        return output;
    }

    private void uninstall() {
        Optional<ModContainer> modContainer = FabricLoader.getInstance().getModContainer("litematicapatcher");
        if (modContainer.isEmpty()) return;

        ModContainer mod = modContainer.get();
        Optional<Path> firstJar = mod.getOrigin().getPaths().stream()
                .filter(path -> path.getFileName().toString().endsWith(".jar"))
                .findFirst();
        if (firstJar.isEmpty()) return;
        Path path = firstJar.get();
        try {
            LOGGER.info("Uninstalling LitematicaPatcher...");

            String os = System.getProperty("os.name").toLowerCase();
            if (os.contains("win")) {
                new ProcessBuilder(
                        "cmd", "/c",
                        "ping 127.0.0.1 -n 3 >nul && del /f /q \"" + path.toAbsolutePath() + "\""
                ).start();
            } else {
                Files.deleteIfExists(path);
            }
        } catch (IOException e) {
            LOGGER.error("Failed to uninstall LitematicaPatcher", e);
        }
    }
}
