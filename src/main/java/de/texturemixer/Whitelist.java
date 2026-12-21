package de.texturemixer;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Zugangsliste: Nur Spieler, deren Ingame-Name in einer Textdatei auf GitHub steht, können die Mod nutzen.
 * Die Liste wird beim Start und danach alle 10 Minuten geladen und zwischengespeichert. Ohne Verbindung gilt die
 * zuletzt gespeicherte Liste. Wichtig: Das ist eine Sperre für Freunde, kein echter Schutz. Wer den Code der jar
 * ändert, kann sie entfernen.
 *
 * Format der Datei: pro Zeile ein Minecraft-Name, Groß- und Kleinschreibung egal. Zeilen mit # davor sind Kommentare.
 */
public final class Whitelist {
    private Whitelist() {}

    /** Ort der Liste: eine Textdatei in einem öffentlichen GitHub-Repo (raw-Adresse). */
    public static final String URL =
            "https://raw.githubusercontent.com/niklasw456-design/pikachu-whitelist/main/whitelist.txt";

    /**
     * Kauf-Hinweis, der Spielern ohne Zugang gezeigt wird. Steht in der Liste auf GitHub als Kommentarzeilen und lässt sich
     * dort ändern, ohne dass die Mod neu verteilt werden muss:
     *   # pay-to: gurke707
     *   # pay-price: 50m
     *   # pay-command: /pay gurke707 50m
     */
    private static volatile String payTo = "gurke707";
    private static volatile String payPrice = "50m";
    private static volatile String payCommand = "/pay gurke707 50m";
    private static volatile long lastFast;

    public static String payTo() { return payTo; }
    public static String payPrice() { return payPrice; }
    public static String payCommand() { return payCommand; }

    private static void readPayInfo(String text) {
        for (String line : text.replace("\uFEFF", "").split("\\R")) {
            String s = line.trim();
            if (!s.startsWith("#")) continue;
            s = s.substring(1).trim();
            int c = s.indexOf(':');
            if (c < 0) continue;
            String key = s.substring(0, c).trim().toLowerCase(Locale.ROOT);
            String val = s.substring(c + 1).trim();
            if (val.isEmpty() || val.length() > 80) continue;
            switch (key) {
                case "pay-to" -> payTo = val;
                case "pay-price" -> payPrice = val;
                case "pay-command" -> payCommand = val;
                default -> { }
            }
        }
    }

    /** Alle Namen in einem Listentext (klein geschrieben). */
    public static Set<String> parseNames(String text) {
        return parse(text);
    }

    public static boolean contains(String name) {
        Set<String> list = names;
        return list != null && name != null && list.contains(name.toLowerCase(Locale.ROOT));
    }

    /** Holt die Liste jetzt, aber höchstens alle minIntervalMs Millisekunden (für das Sperrfenster, damit der Zugang nach der Zahlung schnell kommt). */
    public static void refreshSoon(long minIntervalMs) {
        long now = System.currentTimeMillis();
        if (fetching || now - lastFast < minIntervalMs) return;
        lastFast = now;
        fetchAsync();
    }

    public enum State { CHECKING, ALLOWED, DENIED, OFFLINE }

    private static volatile Set<String> names; // null = noch keine Liste bekannt
    private static volatile boolean allowed; // Ergebnis, damit ok() pro Bild fast nichts kostet
    private static volatile boolean fetchFailed;
    private static volatile boolean fetching;
    private static volatile long nextFetch;
    private static boolean started;

    private static Path cacheFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("pikachu_whitelist_cache.txt");
    }

    /** Beim Start aufrufen: liest den Zwischenspeicher und holt die frische Liste im Hintergrund. */
    public static synchronized void start() {
        if (started) return;
        started = true;
        try {
            Path f = cacheFile();
            if (Files.isRegularFile(f)) {
                String cached = Files.readString(f);
                readPayInfo(cached);
                names = parse(cached);
                recompute();
            }
        } catch (IOException | RuntimeException ignored) {
        }
        fetchAsync();
        ClientTickEvents.END_CLIENT_TICK.register(c -> {
            if (!fetching && System.currentTimeMillis() > nextFetch) fetchAsync();
        });
    }

    private static void fetchAsync() {
        if (fetching) return;
        fetching = true;
        nextFetch = System.currentTimeMillis() + 10 * 60 * 1000L;
        Thread t = new Thread(() -> {
            try {
                HttpURLConnection con = (HttpURLConnection) URI.create(URL + "?t=" + System.currentTimeMillis()).toURL().openConnection();
                con.setConnectTimeout(7000);
                con.setReadTimeout(7000);
                con.setRequestProperty("User-Agent", "PikachuMod");
                con.setRequestProperty("Cache-Control", "no-cache");
                if (con.getResponseCode() != 200) throw new IOException("HTTP " + con.getResponseCode());
                String text;
                try (InputStream in = con.getInputStream()) {
                    text = new String(in.readNBytes(1 << 20), StandardCharsets.UTF_8);
                }
                readPayInfo(text);
                Set<String> parsed = parse(text);
                names = parsed;
                recompute();
                fetchFailed = false;
                try {
                    Files.writeString(cacheFile(), text);
                } catch (IOException ignored) {
                }
            } catch (IOException | RuntimeException e) {
                fetchFailed = true;
                nextFetch = System.currentTimeMillis() + 60 * 1000L; // bei einem Fehler früher erneut versuchen
            } finally {
                fetching = false;
            }
        }, "pikachu-whitelist");
        t.setDaemon(true);
        t.start();
    }

    private static Set<String> parse(String text) {
        Set<String> set = new HashSet<>();
        for (String line : text.replace("\uFEFF", "").split("\\R")) {
            String s = line;
            int hash = s.indexOf('#');
            if (hash >= 0) s = s.substring(0, hash);
            s = s.trim().toLowerCase(Locale.ROOT);
            if (!s.isEmpty()) set.add(s);
        }
        return set;
    }

    public static String playerName() {
        try {
            String n = Minecraft.getInstance().getUser().getName();
            return n == null ? "" : n;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static void recompute() {
        Set<String> list = names;
        allowed = list != null && list.contains(playerName().toLowerCase(Locale.ROOT));
    }

    public static State state() {
        if (names == null) return fetchFailed ? State.OFFLINE : State.CHECKING;
        return allowed ? State.ALLOWED : State.DENIED;
    }

    /** Darf dieser Spieler die Mod nutzen? */
    public static boolean ok() {
        return allowed;
    }
}
