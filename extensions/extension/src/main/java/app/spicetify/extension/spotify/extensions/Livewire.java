package app.spicetify.extension.spotify.extensions;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.widget.EditText;
import android.widget.LinearLayout;
import app.spicetify.extension.spotify.settings.SpotifySheet;
import app.spicetify.extension.spotify.settings.SpotifyStyle;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * LIVEWIRE, a private concert log and CD library, from a song's or an artist's menu: what it knows
 * about the song's album (its list, your rating and the album coach's note), adding the album to To
 * hear, marking it heard, and the shows and albums it has of an artist. Android only: it has no
 * desktop extension to port, though LIVEWIRE has a desktop one of its own.
 * <p>
 * It reaches LIVEWIRE with a Cloudflare Access service token typed into its settings, which stays in
 * this app's own storage and goes only to the LIVEWIRE address.
 */
final class Livewire extends Port {
    static final String ID = "livewire";
    static final String DEFAULT_ADDRESS = "https://livewire.trevisan.dev";
    private static final String PREFS = "spicetify_livewire";
    private static final String ADDRESS = "address";
    private static final String CLIENT_ID = "client_id";
    private static final String CLIENT_SECRET = "client_secret";
    private static final int TIMEOUT_MILLIS = 15_000;
    private static final int MAX_BYTES = 1024 * 1024;
    private static final String ALBUM_TITLE = "Album in LIVEWIRE";
    private static final String BAND_TITLE = "Band in LIVEWIRE";

    /** One daemon thread for LIVEWIRE's requests, which block. */
    private static final ExecutorService NETWORK = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "LIVEWIRE");
        thread.setDaemon(true);
        return thread;
    });

    /** LIVEWIRE's side of a request: a test puts its own here. */
    interface Server {
        /** The JSON answer to {@code method} {@code path}, with {@code body} or null. It blocks. */
        JSONObject call(Context context, String method, String path, JSONObject body) throws IOException, JSONException;
    }

    static Server server = Livewire::blockingCall;

    Livewire() {
        super(ID, null, "LIVEWIRE",
                "From the Spicetify item in a song's or artist's menu, see the album or band in LIVEWIRE: your list, "
                        + "rating, the coach's note and your shows. Add albums to To hear and mark them heard. Needs your LIVEWIRE key.");
    }

    @Override
    List<Action> trackActions(String uri) {
        if (Links.id(uri, Links.TRACK) == null) return Collections.emptyList();
        return Collections.singletonList(new Action(ALBUM_TITLE, activity -> {
            if (!hasKey(activity)) return;
            findAlbum(activity, uri);
        }));
    }

    @Override
    List<Action> artistActions(String uri) {
        if (Links.id(uri, Links.ARTIST) == null) return Collections.emptyList();
        return Collections.singletonList(new Action(BAND_TITLE, activity -> {
            if (!hasKey(activity)) return;
            // The menu already read the artist's name, so this needs no request.
            String name = ExtensionMenus.label(uri)[0];
            if (!"Unnamed artist".equals(name)) {
                lookUpBand(activity, name);
                return;
            }
            entity(activity, uri, body -> {
                String found = artistName(body);
                if (found == null) throw new IOException("Spotify didn't say the artist's name");
                lookUpBand(activity, found);
            });
        }));
    }

    /* ---------- Spotify's metadata service, which the app itself reads ---------- */

    private static void entity(Activity activity, String uri, RandomSong.Step then) {
        Context app = activity.getApplicationContext();
        PlayerBridge.call(Esperanto.METADATA, "GetEntity", Esperanto.getEntity(uri), RandomSong.step(
                body -> then.run(body),
                (reason, e) -> RandomSong.tell(app, ID, "Couldn't read it from Spotify: " + reason)));
    }

    /**
     * The song's album, from its metadata: {@code GetEntityResponse{1 item}}, where the item holds a
     * {@code Track{2 name, 3 album{1 gid, 2 name, 3 artist*{2 name}, 6 date{1 year}}, 4 artist*}}. The
     * item's case for a track isn't pinned here: each message in it is read as a track until one has
     * an album.
     */
    static AlbumRef albumOfTrackEntity(byte[] body) throws IOException {
        Wire.Reader response = new Wire.Reader(body);
        while (response.next()) {
            if (response.field() != 1 || response.type() != 2) {
                response.skip();
                continue;
            }
            Wire.Reader item = new Wire.Reader(response.bytes());
            while (item.next()) {
                if (item.type() != 2) {
                    item.skip();
                    continue;
                }
                byte[] candidate = item.bytes();
                try {
                    AlbumRef found = trackAlbum(candidate);
                    if (found != null) return found;
                } catch (IOException notATrack) {
                    // another case of the item
                }
            }
        }
        return null;
    }

    private static AlbumRef trackAlbum(byte[] track) throws IOException {
        Wire.Reader reader = new Wire.Reader(track);
        String trackArtist = null;
        byte[] album = null;
        while (reader.next()) {
            if (reader.field() == 3 && reader.type() == 2) album = reader.bytes();
            else if (reader.field() == 4 && reader.type() == 2 && trackArtist == null) trackArtist = name(reader.bytes());
            else reader.skip();
        }
        return album == null ? null : albumRef(album, trackArtist);
    }

    /** {@code Album{1 gid, 2 name, 3 artist*, 6 date{1 year}}}, filed under its own first artist. */
    static AlbumRef albumRef(byte[] album, String fallbackArtist) throws IOException {
        Wire.Reader reader = new Wire.Reader(album);
        String title = null;
        String artist = null;
        String link = null;
        int year = 0;
        while (reader.next()) {
            int field = reader.field();
            if (field == 1 && reader.type() == 2) {
                byte[] gid = reader.bytes();
                if (gid.length == 16) link = "https://open.spotify.com/album/" + Esperanto.base62(gid);
            } else if (field == 2 && reader.type() == 2) {
                title = reader.string();
            } else if (field == 3 && reader.type() == 2 && artist == null) {
                artist = name(reader.bytes());
            } else if (field == 6 && reader.type() == 2) {
                year = year(reader.bytes());
            } else {
                reader.skip();
            }
        }
        if (title == null || title.isEmpty()) return null;
        String by = artist != null ? artist : fallbackArtist;
        return by == null ? null : new AlbumRef(by, title, year, link);
    }

    /** A {@code {1 gid, 2 name}} message's name. */
    private static String name(byte[] message) throws IOException {
        Wire.Reader reader = new Wire.Reader(message);
        while (reader.next()) {
            if (reader.field() == 2 && reader.type() == 2) return reader.string();
            reader.skip();
        }
        return null;
    }

    /** {@code Date{1 year}}: a sint32, so zigzag, though a plain one is read too. */
    private static int year(byte[] date) throws IOException {
        Wire.Reader reader = new Wire.Reader(date);
        while (reader.next()) {
            if (reader.field() == 1 && reader.type() == 0) {
                long raw = reader.varint();
                long zigzag = (raw >>> 1) ^ -(raw & 1);
                if (zigzag > 1800 && zigzag < 2200) return (int) zigzag;
                return raw > 1800 && raw < 2200 ? (int) raw : 0;
            }
            reader.skip();
        }
        return 0;
    }

    /** An artist's name from {@code GetEntityResponse{1 item{case{2 name}}}}. */
    static String artistName(byte[] body) throws IOException {
        Wire.Reader response = new Wire.Reader(body);
        while (response.next()) {
            if (response.field() != 1 || response.type() != 2) {
                response.skip();
                continue;
            }
            Wire.Reader item = new Wire.Reader(response.bytes());
            while (item.next()) {
                if (item.type() != 2) {
                    item.skip();
                    continue;
                }
                try {
                    String found = name(item.bytes());
                    if (found != null && !found.isEmpty()) return found;
                } catch (IOException notAnArtist) {
                    // another case of the item
                }
            }
        }
        return null;
    }

    /**
     * The song's album: the metadata service first, then, for the playing song, the player's own
     * state, which names the album but gives the song's artist.
     */
    private static void findAlbum(Activity activity, String uri) {
        Context app = activity.getApplicationContext();
        Esperanto.PlayerState state = PlayerBridge.lastState();
        AlbumRef playing = state != null && uri.equals(state.trackUri) && state.albumName != null && state.artistName != null
                ? new AlbumRef(state.artistName, state.albumName, 0, Links.id(state.albumUri, "album") == null ? null
                        : "https://open.spotify.com/album/" + Links.id(state.albumUri, "album"))
                : null;
        PlayerBridge.call(Esperanto.METADATA, "GetEntity", Esperanto.getEntity(uri), RandomSong.step(
                body -> {
                    AlbumRef found = albumOfTrackEntity(body);
                    if (found == null) found = playing;
                    if (found == null) throw new IOException("Spotify didn't say which album this song is on");
                    lookUpAlbum(activity, found);
                },
                (reason, e) -> {
                    if (playing != null) lookUpAlbum(activity, playing);
                    else RandomSong.tell(app, ID, "Couldn't read the album from Spotify: " + reason);
                }));
    }

    /* ---------- the song's album ---------- */

    /** A song's album as LIVEWIRE files it: artist, title, year and its open.spotify.com link. */
    static final class AlbumRef {
        final String artist;
        final String title;
        final int year;
        final String link;

        AlbumRef(String artist, String title, int year, String link) {
            this.artist = artist;
            this.title = title;
            this.year = year;
            this.link = link;
        }
    }

    private static void lookUpAlbum(Activity activity, AlbumRef ref) {
        String path = "/api/ext/album?artist=" + Uri.encode(ref.artist) + "&title=" + Uri.encode(ref.title);
        request(activity, "GET", path, null, answer -> albumSheet(activity, ref, answer.optJSONObject("album")));
    }

    private static void albumSheet(Activity activity, AlbumRef ref, JSONObject album) {
        String title = album == null ? ref.title : album.optString("title", ref.title);
        String by = ref.artist + (ref.year > 0 ? " · " + ref.year : "");
        SpotifySheet sheet = new SpotifySheet(activity, title, by);
        LinearLayout rows = SpotifyStyle.column(sheet.getContext());
        for (String[] row : albumRows(album)) SpotifyStyle.infoRow(rows, row[0], row[1]);
        sheet.scrolling(rows);
        if (album == null) {
            sheet.primary("Add to To hear", () -> {
                JSONObject body = new JSONObject();
                try {
                    body.put("artist", ref.artist).put("title", ref.title);
                    if (ref.year > 0) body.put("year", ref.year);
                    if (ref.link != null) body.put("link", ref.link);
                } catch (JSONException impossible) {
                    throw new IllegalStateException(impossible);
                }
                request(activity, "POST", "/api/ext/album", body, answer -> {
                    JSONObject added = answer.optJSONObject("album");
                    RandomSong.tell(activity, ID, answer.optBoolean("created")
                            ? "Added " + ref.title + " to To hear"
                            : ref.title + " was already in LIVEWIRE: " + statusName(added == null ? "" : added.optString("status")));
                });
                return true;
            });
        } else if (!album.optString("status").equals("heard") || album.isNull("rating")) {
            String id = album.optString("id");
            sheet.primary(album.optString("status").equals("owned") ? "Rate it" : "Mark as heard", () -> {
                rateSheet(activity, id, title);
                return true;
            });
        }
        sheet.secondary("Close").show();
    }

    /** The sheet's lines for LIVEWIRE's answer: its list, your rating and the coach's note, or that it isn't there. */
    static List<String[]> albumRows(JSONObject album) {
        List<String[]> rows = new ArrayList<>();
        if (album == null) {
            rows.add(new String[] {"Not in LIVEWIRE yet", "Add it and it waits on your To hear list."});
            return rows;
        }
        rows.add(new String[] {statusName(album.optString("status")), album.isNull("rating") ? "Not rated yet" : "Your rating: " + score(album.optDouble("rating"))});
        JSONObject coach = album.optJSONObject("coach");
        if (coach != null) {
            String lane = coach.optString("lane");
            String pitch = coach.optString("pitch");
            String verdict = coach.optString("verdict");
            rows.add(new String[] {"Why the coach picked it", (lane.isEmpty() ? "" : lane + ". ") + pitch});
            if (!verdict.isEmpty()) rows.add(new String[] {"What you said", verdict});
        }
        return rows;
    }

    static String statusName(String status) {
        switch (status) {
            case "owned": return "In your collection";
            case "buy": return "On your To buy list";
            case "listen": return "On your To hear list";
            case "heard": return "Heard";
            default: return "In LIVEWIRE";
        }
    }

    /** 8.0 is "8", 7.5 stays "7.5". */
    static String score(double rating) {
        return rating == Math.rint(rating) ? String.valueOf((int) rating) : String.format(Locale.ROOT, "%.1f", rating);
    }

    /** A score from 0 to 10 in halves, or null for none; a comma works as the decimal point. */
    static Double readScore(String text) {
        String clean = text.trim().replace(',', '.');
        if (clean.isEmpty()) return null;
        try {
            double value = Double.parseDouble(clean);
            return value >= 0 && value <= 10 && Math.rint(value * 2) == value * 2 ? value : Double.NaN;
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private static void rateSheet(Activity activity, String id, String title) {
        EditText input = new EditText(activity);
        input.setHint("Score from 0 to 10, or leave it empty");
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        SpotifyStyle.style(input);
        SpotifySheet sheet = new SpotifySheet(activity, title, "How was it?");
        sheet.view(input).primary("Save", () -> {
            Double value = readScore(input.getText().toString());
            if (value != null && value.isNaN()) {
                input.requestFocus();
                input.setError("A score is 0 to 10, in halves, like 7.5.");
                return false;
            }
            JSONObject body = new JSONObject();
            try {
                if (value != null) body.put("rating", value);
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
            request(activity, "POST", "/api/ext/album/" + Uri.encode(id) + "/heard", body,
                    answer -> RandomSong.tell(activity, ID, value == null ? "Marked " + title + " as heard"
                            : "Saved " + score(value) + " for " + title));
            return true;
        }).secondary("Cancel").show();
    }

    /* ---------- the artist ---------- */

    private static void lookUpBand(Activity activity, String name) {
        request(activity, "GET", "/api/ext/band?name=" + Uri.encode(name), null,
                answer -> InfoSheet.show(activity, ID, name, bandRows(answer, today())));
    }

    static String today() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new java.util.Date());
    }

    /** Your shows of the band, the next one first, then its albums in LIVEWIRE. */
    static List<InfoSheet.Row> bandRows(JSONObject answer, String today) {
        List<InfoSheet.Row> next = new ArrayList<>();
        List<InfoSheet.Row> seen = new ArrayList<>();
        JSONArray shows = answer.optJSONArray("shows");
        for (int i = 0; shows != null && i < shows.length(); i++) {
            JSONObject show = shows.optJSONObject(i);
            if (show == null) continue;
            String date = show.optString("date");
            String place = join(", ", show.optString("venue"), show.optString("city"));
            boolean coming = !date.isEmpty() && date.compareTo(today) >= 0;
            if (coming) {
                next.add(new InfoSheet.Row("Next: " + InfoSheet.date(date, "day"),
                        join(" · ", place, show.optString("ticket").equals("purchased") ? "you have a ticket" : ""), null));
            } else if (show.optString("ticket").equals("attended")) {
                String rated = show.isNull("rating") ? "" : "you gave it " + score(show.optDouble("rating"));
                seen.add(new InfoSheet.Row(date.isEmpty() ? "Seen live" : "Seen " + InfoSheet.date(date, "day"), join(" · ", place, rated), null));
            }
        }
        List<InfoSheet.Row> rows = new ArrayList<>();
        JSONObject band = answer.optJSONObject("band");
        if (band != null) {
            String genre = band.isNull("genre") ? "" : band.optString("genre");
            String about = band.isNull("about") ? "" : band.optString("about");
            if (!genre.isEmpty() || !about.isEmpty()) {
                rows.add(new InfoSheet.Row(genre.isEmpty() ? about : genre, genre.isEmpty() ? null : (about.isEmpty() ? null : about), null));
            }
        }
        rows.addAll(next);
        // The latest show first.
        Collections.reverse(seen);
        rows.addAll(seen);
        JSONArray albums = answer.optJSONArray("albums");
        for (int i = 0; albums != null && i < albums.length(); i++) {
            JSONObject album = albums.optJSONObject(i);
            if (album == null) continue;
            String year = album.optInt("year", 0) > 0 ? String.valueOf(album.optInt("year")) : "";
            String rating = album.isNull("rating") ? "" : score(album.optDouble("rating"));
            rows.add(new InfoSheet.Row(album.optString("title"), join(" · ", year, statusName(album.optString("status")), rating), null));
        }
        boolean nothing = next.isEmpty() && seen.isEmpty() && (albums == null || albums.length() == 0);
        if (nothing) {
            rows.add(new InfoSheet.Row(answer.isNull("band") ? "Not in LIVEWIRE" : "Nothing here yet",
                    "No shows or albums of theirs in LIVEWIRE.", null));
        }
        return rows;
    }

    private static String join(String separator, String... parts) {
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isEmpty()) continue;
            if (out.length() > 0) out.append(separator);
            out.append(part);
        }
        return out.toString();
    }

    /* ---------- the key and the requests ---------- */

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static boolean hasKey(Activity activity) {
        SharedPreferences p = prefs(activity);
        if (!p.getString(CLIENT_ID, "").isEmpty() && !p.getString(CLIENT_SECRET, "").isEmpty()) return true;
        RandomSong.tell(activity, ID, "Add your LIVEWIRE key in Spicetify settings, under LIVEWIRE.");
        return false;
    }

    /** Only https, so the key never travels in the clear. */
    static String cleanAddress(String text) {
        String address = text.trim().replaceAll("/+$", "");
        return address.matches("https://[A-Za-z0-9.-]+(:\\d+)?") ? address : null;
    }

    /** Runs {@code method path} on the LIVEWIRE thread and hands the answer to {@code then} on the main thread. */
    private static void request(Activity activity, String method, String path, JSONObject body, java.util.function.Consumer<JSONObject> then) {
        Context app = activity.getApplicationContext();
        NETWORK.execute(() -> {
            try {
                JSONObject answer = server.call(app, method, path, body);
                new Handler(Looper.getMainLooper()).post(() -> {
                    try {
                        then.accept(answer);
                    } catch (Throwable e) {
                        Log.w("Spicetify", "LIVEWIRE's answer failed", e);
                        RandomSong.tell(app, ID, "LIVEWIRE: " + e);
                    }
                });
            } catch (Throwable e) {
                RandomSong.tell(app, ID, "LIVEWIRE: " + (e.getMessage() == null ? String.valueOf(e) : e.getMessage()));
            }
        });
    }

    private static JSONObject blockingCall(Context context, String method, String path, JSONObject body) throws IOException, JSONException {
        SharedPreferences p = prefs(context);
        String address = cleanAddress(p.getString(ADDRESS, DEFAULT_ADDRESS));
        if (address == null) throw new IOException("its address has to start with https://");
        HttpURLConnection connection = (HttpURLConnection) new URL(address + path).openConnection();
        try {
            connection.setConnectTimeout(TIMEOUT_MILLIS);
            connection.setReadTimeout(TIMEOUT_MILLIS);
            connection.setInstanceFollowRedirects(false); // a redirect is Access's sign-in page: the key was turned away
            connection.setRequestMethod(method);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("CF-Access-Client-Id", p.getString(CLIENT_ID, ""));
            connection.setRequestProperty("CF-Access-Client-Secret", p.getString(CLIENT_SECRET, ""));
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(bytes);
                }
            }
            int code = connection.getResponseCode();
            if (code >= 300 && code < 400) throw new IOException("the key was turned away. Check it in Spicetify settings.");
            InputStream stream = code < 400 ? connection.getInputStream() : connection.getErrorStream();
            String text = stream == null ? "" : read(stream);
            JSONObject answer = text.trim().startsWith("{") ? new JSONObject(text) : new JSONObject();
            if (code == 401 || code == 403) throw new IOException(answer.optString("error", "the key was turned away. Check it in Spicetify settings."));
            if (code >= 400) throw new IOException(answer.optString("error", "it answered " + code));
            return answer;
        } finally {
            connection.disconnect();
        }
    }

    private static String read(InputStream stream) throws IOException {
        try (InputStream in = stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
                if (out.size() > MAX_BYTES) throw new IOException("its answer was too long");
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    @Override
    void settingsRows(LinearLayout rows, LinearLayout whileOn) {
        LinearLayout holder = SpotifyStyle.column(rows.getContext());
        rows.addView(holder);
        draw(holder);
    }

    private static void draw(LinearLayout holder) {
        Context context = holder.getContext();
        holder.removeAllViews();
        SharedPreferences p = prefs(context);
        boolean saved = !p.getString(CLIENT_ID, "").isEmpty() && !p.getString(CLIENT_SECRET, "").isEmpty();
        SpotifyStyle.actionRow(holder, "LIVEWIRE key", saved ? "Saved on this phone" : "Not set: paste the Client ID and Secret",
                view -> Skips.tap(ID, () -> keySheet(context, () -> draw(holder))));
        SpotifyStyle.actionRow(holder, "LIVEWIRE address", p.getString(ADDRESS, DEFAULT_ADDRESS),
                view -> Skips.tap(ID, () -> addressSheet(context, () -> draw(holder))));
    }

    private static void keySheet(Context context, Runnable changed) {
        EditText id = field(context, "Client ID", false);
        EditText secret = field(context, "Client Secret", true);
        LinearLayout both = SpotifyStyle.column(context);
        both.addView(id);
        both.addView(secret);
        new SpotifySheet(context, "LIVEWIRE key", "The service token from Cloudflare Access. It stays on this phone.")
                .view(both)
                .primary("Save", () -> {
                    String a = id.getText().toString().trim();
                    String b = secret.getText().toString().trim();
                    if (a.isEmpty() || b.isEmpty()) {
                        (a.isEmpty() ? id : secret).setError("Paste both.");
                        return false;
                    }
                    prefs(context).edit().putString(CLIENT_ID, a).putString(CLIENT_SECRET, b).apply();
                    Extensions.status(ID, "Key saved");
                    changed.run();
                    return true;
                })
                .secondary("Cancel")
                .show();
    }

    private static void addressSheet(Context context, Runnable changed) {
        EditText input = field(context, DEFAULT_ADDRESS, false);
        input.setText(prefs(context).getString(ADDRESS, DEFAULT_ADDRESS));
        new SpotifySheet(context, "LIVEWIRE address", null)
                .view(input)
                .primary("Save", () -> {
                    String address = cleanAddress(input.getText().toString().isEmpty() ? DEFAULT_ADDRESS : input.getText().toString());
                    if (address == null) {
                        input.setError("An https:// address, like " + DEFAULT_ADDRESS);
                        return false;
                    }
                    prefs(context).edit().putString(ADDRESS, address).apply();
                    changed.run();
                    return true;
                })
                .secondary("Cancel")
                .show();
    }

    private static EditText field(Context context, String hint, boolean secret) {
        EditText input = new EditText(context);
        input.setHint(hint);
        input.setSingleLine(true);
        // A visible-password field keeps the keyboard from learning or correcting what's pasted.
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
        SpotifyStyle.style(input);
        return input;
    }
}
