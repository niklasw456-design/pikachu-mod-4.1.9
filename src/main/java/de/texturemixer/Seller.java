package de.texturemixer;

import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Verkäufer-Modus für den Zweitaccount: erkennt im Chat eine erhaltene Zahlung und trägt den Zahler in die Zugangsliste auf GitHub ein.
 *
 * Der Modus ist nur aktiv, wenn die Datei config/pikachu_seller.txt mit einem GitHub-Schlüssel existiert und der Account
 * genau der ist, an den gezahlt werden soll (pay-to in der Liste). Der Schlüssel steht NICHT in der jar.
 * Er braucht nur das Recht "Contents: Read and write" für das eine Repo pikachu-whitelist.
 *
 * Datei config/pikachu_seller.txt (pro Zeile key=value):
 *   token=github_pat_...                 (Pflicht)
 *   pattern=...                          (Regex für die Zahlungsmeldung; Gruppe 1 = Name, Gruppe 2 = Betrag; sonst Standard)
 *   min=50m                              (Mindestbetrag; sonst der Preis aus der Liste)
 *
 * Sicherheit: Es zählen nur Systemnachrichten (kein Spieler-Chat), die der Regex vom ersten bis zum letzten Zeichen entsprechen.
 */
public final class Seller {
    private Seller() {}

    private static final String API =
            "https://api.github.com/repos/niklasw456-design/pikachu-whitelist/contents/whitelist.txt";

    /**
     * Standard-Muster für die Meldung des Servers: "[HugoSMP] Du hast $2.900.000 von Gurke707 erhalten."
     * Benannte Gruppen: name = Zahler, amount = Betrag. Der Rang/Tag in eckigen Klammern vorn ist optional.
     */
    private static final String DEFAULT_PATTERN =
            "^(?:\\[[^\\]]{1,24}\\]\\s*)*Du hast \\$(?<amount>[0-9][0-9.,]*\\s?[kKmMbBtT]?) von (?<name>[A-Za-z0-9_]{3,16}) erhalten\\.?$";

    private static String token;
    private static Pattern pattern;
    private static String minOverride;
    private static final Set<String> handled = new HashSet<>();
    private static boolean started;

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("pikachu_seller.txt");
    }

    private static Path logFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("pikachu_seller_log.txt");
    }

    public static synchronized void start() {
        if (started) return;
        started = true;
        try {
            Path f = file();
            if (!Files.isRegularFile(f)) return; // kein Verkäufer-Modus
            String pat = DEFAULT_PATTERN;
            for (String line : Files.readAllLines(f)) {
                int i = line.indexOf('=');
                if (i < 0 || line.trim().startsWith("#")) continue;
                String k = line.substring(0, i).trim().toLowerCase(Locale.ROOT), v = line.substring(i + 1).trim();
                switch (k) {
                    case "token" -> token = v;
                    case "pattern" -> { if (!v.isEmpty()) pat = v; }
                    case "min" -> minOverride = v;
                    default -> { }
                }
            }
            if (token == null || token.isBlank()) return;
            pattern = Pattern.compile(pat);
        } catch (IOException | RuntimeException e) {
            token = null;
            return;
        }
        // Nur Systemnachrichten (Zahlungsmeldungen des Servers), nie Spieler-Chat
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay) onMessage(message.getString());
        });
    }

    private static void onMessage(String text) {
        if (token == null || pattern == null || !Whitelist.ok()) return;
        if (!Whitelist.playerName().equalsIgnoreCase(Whitelist.payTo())) return; // nur der Verkaufs-Account
        Matcher m = pattern.matcher(text.trim());
        if (!m.matches() || m.groupCount() < 2) return;
        String name, amountText;
        try {
            name = m.group("name");
            amountText = m.group("amount").trim();
        } catch (IllegalArgumentException e) { // eigenes Muster ohne benannte Gruppen: 1 = Name, 2 = Betrag
            name = m.group(1);
            amountText = m.group(2).trim();
        }
        if (name == null || amountText == null) return;
        if (!name.matches("[A-Za-z0-9_]{3,16}")) return;
        double amount = parseAmount(amountText);
        double min = parseAmount(minOverride != null ? minOverride : Whitelist.payPrice());
        if (amount < 0 || min < 0) return;
        if (amount < min) {
            note(name, amountText, "too little (needs " + Whitelist.payPrice() + ")", false);
            return;
        }
        String key = name.toLowerCase(Locale.ROOT);
        synchronized (handled) {
            if (!handled.add(key + "|" + System.currentTimeMillis() / 5000)) return; // doppelte Meldung
        }
        Thread t = new Thread(() -> {
            try {
                boolean added = addToList(name, amountText);
                note(name, amountText, added ? "added to the access list" : "was already on the list", added);
            } catch (IOException | RuntimeException e) {
                note(name, amountText, "FAILED: " + e.getMessage(), false);
            }
        }, "pikachu-seller");
        t.setDaemon(true);
        t.start();
    }

    /** "50m", "1.5b", "50,000,000", "$250k" -> Zahl. -1 bei Unsinn. */
    static double parseAmount(String raw) {
        if (raw == null) return -1;
        String s = raw.replace("$", "").replace(" ", "").toLowerCase(Locale.ROOT);
        // 2.900.000 oder 2,900,000: Punkte/Kommas sind Tausendertrenner; sonst ist ein einzelner Punkt ein Dezimalpunkt (1.5m)
        if (s.matches("[0-9]{1,3}([.,][0-9]{3})+[kmbt]?")) s = s.replace(".", "").replace(",", "");
        else s = s.replace(",", "");
        Matcher m = Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)([kmbt]?)$").matcher(s);
        if (!m.matches()) return -1;
        double v = Double.parseDouble(m.group(1));
        return switch (m.group(2)) {
            case "k" -> v * 1e3;
            case "m" -> v * 1e6;
            case "b" -> v * 1e9;
            case "t" -> v * 1e12;
            default -> v;
        };
    }

    /** Trägt den Namen in whitelist.txt auf GitHub ein. true = neu eingetragen, false = stand schon drin. */
    @SuppressWarnings("unchecked")
    private static boolean addToList(String name, String amountText) throws IOException {
        for (int attempt = 0; attempt < 3; attempt++) {
            HttpURLConnection get = open("GET");
            if (get.getResponseCode() != 200) throw new IOException("GitHub read " + get.getResponseCode());
            Map<String, Object> j = (Map<String, Object>) Json.parse(read(get));
            String sha = String.valueOf(j.get("sha"));
            String content = new String(Base64.getMimeDecoder().decode(String.valueOf(j.get("content"))), StandardCharsets.UTF_8);
            if (Whitelist.parseNames(content).contains(name.toLowerCase(Locale.ROOT))) return false;
            String sep = content.isEmpty() || content.endsWith("\n") ? "" : "\n";
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
            String updated = content + sep + name + " # paid " + amountText.replace("#", "") + " on " + stamp + "\n";
            String body = "{\"message\":\"Add " + name + "\",\"content\":\""
                    + Base64.getEncoder().encodeToString(updated.getBytes(StandardCharsets.UTF_8))
                    + "\",\"sha\":\"" + sha.replace("\"", "") + "\"}";
            HttpURLConnection put = open("PUT");
            put.setDoOutput(true);
            put.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = put.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = put.getResponseCode();
            if (code == 200 || code == 201) {
                Whitelist.refreshSoon(0);
                return true;
            }
            if (code != 409 && code != 422) throw new IOException("GitHub write " + code);
            // Konflikt (die Liste wurde gerade geändert): neu laden und noch einmal versuchen
        }
        throw new IOException("GitHub busy, try again");
    }

    private static HttpURLConnection open(String method) throws IOException {
        HttpURLConnection con = (HttpURLConnection) URI.create(API).toURL().openConnection();
        con.setRequestMethod(method);
        con.setConnectTimeout(10000);
        con.setReadTimeout(10000);
        con.setRequestProperty("Authorization", "Bearer " + token);
        con.setRequestProperty("Accept", "application/vnd.github+json");
        con.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        con.setRequestProperty("User-Agent", "PikachuMod");
        return con;
    }

    private static String read(HttpURLConnection con) throws IOException {
        try (InputStream in = con.getInputStream()) {
            return new String(in.readNBytes(1 << 20), StandardCharsets.UTF_8);
        }
    }

    /** Meldung im Chat (nur für dich sichtbar) und Eintrag in config/pikachu_seller_log.txt. Der Schlüssel taucht nie auf. */
    private static void note(String name, String amount, String what, boolean good) {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        try {
            Files.writeString(logFile(), stamp + " " + name + " " + amount + " -> " + what + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
        }
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.displayClientMessage(Component.literal("[Pikachu Seller] " + name + " (" + amount + "): " + what), false);
            }
        });
    }
}
