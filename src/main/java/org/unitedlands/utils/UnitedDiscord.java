package org.unitedlands.utils;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

public class UnitedDiscord {

    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS    = 10_000;

    UnitedDiscord() {}

    /**
     * Posts an embed to a Discord webhook. Blocking network call: run it off the main thread.
     *
     * <p>Replacement values are inserted as JSON string content, so placeholders in the embed
     * template must sit inside a JSON string (or be plain numbers). Values are escaped and
     * {@code @everyone}/{@code @here} in them are neutralised; the caller's map is not modified.
     */
    public void sendEmbed(String webhookUrl, String embed, String pingRoleId, Map<String, String> replacements) {
        if (webhookUrl == null || embed == null)
            return;

        HttpURLConnection connection = null;
        try {
            var values = replacements != null ? new HashMap<>(replacements) : new HashMap<String, String>();
            var payload = embed;
            for (var entry : values.entrySet())
                payload = payload.replace("{" + entry.getKey() + "}", escapeJson(neutraliseMentions(entry.getValue())));

            // Inserted after the user values so a value containing "{ping-role}" can't trigger a ping
            var ping = pingRoleId != null && !pingRoleId.isEmpty() ? "<@&" + escapeJson(pingRoleId) + ">" : "";
            payload = payload.replace("{ping-role}", ping);

            connection = (HttpURLConnection) URI.create(webhookUrl).toURL().openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");

            try (OutputStream os = connection.getOutputStream()) {
                os.write(payload.getBytes(StandardCharsets.UTF_8));
            }

            var responseCode = connection.getResponseCode();
            if (responseCode < 200 || responseCode >= 300)
                United.logger().error("Failed to send Discord embed. Response code: " + responseCode);

            drain(responseCode >= 400 ? connection.getErrorStream() : connection.getInputStream());

        } catch (Exception e) {
            United.logger().error("Error occurred while sending Discord embed: " + e.getMessage());
        } finally {
            if (connection != null)
                connection.disconnect();
        }
    }

    private static String neutraliseMentions(String value) {
        if (value == null)
            return "";

        // Zero-width space breaks the mention without visibly changing the text
        return value.replace("@everyone", "@​everyone").replace("@here", "@​here");
    }

    private static String escapeJson(String value) {
        var sb = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"'  -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20)
                        sb.append(String.format("\\u%04x", (int) c));
                    else
                        sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    private static void drain(InputStream stream) {
        if (stream == null)
            return;

        try (stream) {
            stream.readAllBytes();
        } catch (Exception ignored) {
            // Nothing useful to do with a failed response body
        }
    }

}
