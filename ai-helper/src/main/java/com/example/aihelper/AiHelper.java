package com.example.aihelper;

import com.google.gson.*;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;

public class AiHelper implements ModInitializer {
    private static final Set<String> ALLOWED = Set.of("fill", "setblock", "clone", "give", "summon",
            "effect", "time", "weather", "tp", "teleport", "enchant", "xp", "experience");
    private static final int MAX_COMMANDS = 150;
    private final HttpClient http = HttpClient.newHttpClient();
    private volatile boolean busy;

    @Override
    public void onInitialize() {
        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message, player, params) -> {
            String text = message.signedContent();
            if (text.equals("!apikey") || text.startsWith("!apikey ")) {
                saveKey(player, text.substring(7).trim());
                return false;
            }
            if (!text.startsWith("!ai ")) return true;
            handle(player, text.substring(4).trim());
            return false;
        });
    }

    private void say(ServerPlayer player, String text) {
        player.sendSystemMessage(Component.literal("[AI] " + text));
    }

    private Properties config() throws Exception {
        Path file = FabricLoader.getInstance().getConfigDir().resolve("aihelper.properties");
        if (!Files.exists(file)) {
            Files.writeString(file, "apiKey=\nplayer=\nmodel=gemini-3.8-flash\n");
        }
        Properties p = new Properties();
        try (var reader = Files.newBufferedReader(file)) {
            p.load(reader);
        }
        return p;
    }

    private void saveKey(ServerPlayer player, String key) {
        try {
            Properties cfg = config();
            String name = player.getName().getString();
            String owner = cfg.getProperty("player", "").trim();
            if (!owner.isEmpty() && !owner.equalsIgnoreCase(name)) {
                say(player, "You are not allowed to change the key.");
                return;
            }
            if (key.isEmpty()) {
                say(player, "Type !apikey followed by your key.");
                return;
            }
            cfg.setProperty("apiKey", key);
            cfg.setProperty("player", name);
            Path file = FabricLoader.getInstance().getConfigDir().resolve("aihelper.properties");
            try (var writer = Files.newBufferedWriter(file)) {
                cfg.store(writer, "AI Helper settings. Keep private.");
            }
            say(player, "API key saved. Try !ai hi");
        } catch (Exception e) {
            say(player, "Could not save the key.");
        }
    }

    private void handle(ServerPlayer player, String request) {
        try {
            Properties cfg = config();
            String key = cfg.getProperty("apiKey", "").trim();
            String owner = cfg.getProperty("player", "").trim();
            if (key.isEmpty() || owner.isEmpty()) {
                say(player, "Set your key first: !apikey YOUR_KEY");
                return;
            }
            if (!player.getName().getString().equalsIgnoreCase(owner)) {
                say(player, "You are not allowed to use the assistant.");
                return;
            }
            if (busy) {
                say(player, "Still working on the last request.");
                return;
            }
            busy = true;
            say(player, "Thinking...");
            MinecraftServer server = player.level().getServer();
            BlockPos pos = player.blockPosition();
            String facing = player.getDirection().getName();
            ask(key, cfg.getProperty("model", "gemini-3.8-flash").trim(), request, pos, facing)
                    .whenComplete((reply, error) -> server.execute(() -> {
                        busy = false;
                        if (error != null) {
                            say(player, "Error: " + error.getMessage());
                            return;
                        }
                        run(server, player, reply);
                    }));
        } catch (Exception e) {
            busy = false;
            say(player, "Error: " + e.getMessage());
        }
    }

    private CompletableFuture<JsonObject> ask(String key, String model, String request, BlockPos pos, String facing) {
        String system = """
                You are an assistant inside Minecraft Java Edition 26.4.
                The player stands at x=%d y=%d z=%d facing %s.
                Reply only with JSON: {"say": "short message", "commands": ["..."]}
                Commands have no leading slash. Allowed: %s.
                Use absolute coordinates. For builds, start at least 3 blocks in front of the player,
                use fill for large areas, and add doors, windows, a roof and light.
                At most %d commands. If you cannot do something, say so and send no commands.
                """.formatted(pos.getX(), pos.getY(), pos.getZ(), facing, ALLOWED, MAX_COMMANDS);

        JsonObject body = new JsonObject();
        body.add("systemInstruction", content(system));
        JsonArray contents = new JsonArray();
        JsonObject user = content(request);
        user.addProperty("role", "user");
        contents.add(user);
        body.add("contents", contents);
        JsonObject gen = new JsonObject();
        gen.addProperty("responseMimeType", "application/json");
        body.add("generationConfig", gen);

        HttpRequest req = HttpRequest.newBuilder(URI.create(
                        "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent"))
                .header("x-goog-api-key", key)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(120))
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();

        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).thenApply(res -> {
            if (res.statusCode() != 200) {
                throw new RuntimeException("Gemini returned HTTP " + res.statusCode());
            }
            StringBuilder out = new StringBuilder();
            JsonParser.parseString(res.body()).getAsJsonObject()
                    .getAsJsonArray("candidates").get(0).getAsJsonObject()
                    .getAsJsonObject("content").getAsJsonArray("parts")
                    .forEach(part -> {
                        JsonObject o = part.getAsJsonObject();
                        if (o.has("text") && !o.has("thought")) out.append(o.get("text").getAsString());
                    });
            return JsonParser.parseString(out.toString()).getAsJsonObject();
        });
    }

    private static JsonObject content(String text) {
        JsonObject part = new JsonObject();
        part.addProperty("text", text);
        JsonArray parts = new JsonArray();
        parts.add(part);
        JsonObject content = new JsonObject();
        content.add("parts", parts);
        return content;
    }

    private void run(MinecraftServer server, ServerPlayer player, JsonObject reply) {
        try {
            if (reply.has("say")) say(player, reply.get("say").getAsString());
            if (!reply.has("commands")) return;
            CommandSourceStack source = server.createCommandSourceStack()
                    .withEntity(player)
                    .withLevel(player.level())
                    .withPosition(player.position())
                    .withSuppressedOutput();
            int count = 0;
            for (JsonElement element : reply.getAsJsonArray("commands")) {
                if (count >= MAX_COMMANDS) break;
                String command = element.getAsString().strip();
                if (command.startsWith("/")) command = command.substring(1);
                if (!ALLOWED.contains(command.split(" ")[0])) continue;
                server.getCommands().performPrefixedCommand(source, command);
                count++;
            }
            say(player, "Ran " + count + " commands.");
        } catch (Exception e) {
            say(player, "Could not run the reply: " + e.getMessage());
        }
    }
}
