package app.spicetify.extension.spotify.extensions;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
public class LivewireTest {
    @Test
    public void isAndroidOnlyOnSongAndArtistMenus() {
        assertTrue(Extensions.androidOnly().contains(Livewire.ID));
        Port port = new Livewire();

        assertEquals(Collections.singletonList("Album in LIVEWIRE"), LinksTest.titles(port.trackActions("spotify:track:t1")));
        assertEquals(Collections.singletonList("Band in LIVEWIRE"), LinksTest.titles(port.artistActions("spotify:artist:a1")));
        assertTrue(port.trackActions("spotify:local:Artist:Album:Title:180").isEmpty());
        assertTrue(port.playlistActions("spotify:playlist:p1").isEmpty());
    }

    private static Wire.Writer named(String name) {
        Wire.Writer w = new Wire.Writer();
        w.string(2, name);
        return w;
    }

    private static byte[] trackEntity(boolean withAlbumArtist) {
        Wire.Writer date = new Wire.Writer();
        date.varint(1, 4000); // 2000 as a sint32
        Wire.Writer album = new Wire.Writer();
        album.bytes(1, new byte[16]);
        album.string(2, "Dopethrone");
        if (withAlbumArtist) album.message(3, named("Electric Wizard"));
        album.message(6, date);
        Wire.Writer track = new Wire.Writer();
        track.string(2, "Funeralopolis");
        track.message(3, album);
        track.message(4, named("Guest"));
        Wire.Writer item = new Wire.Writer();
        item.string(1, "abc"); // something that isn't a track comes first
        item.message(2, track);
        Wire.Writer response = new Wire.Writer();
        response.message(1, item);
        return response.toByteArray();
    }

    @Test
    public void readsTheSongsAlbumFromSpotifysMetadata() throws Exception {
        Livewire.AlbumRef ref = Livewire.albumOfTrackEntity(trackEntity(true));

        assertEquals("Electric Wizard", ref.artist);
        assertEquals("Dopethrone", ref.title);
        assertEquals(2000, ref.year);
        assertEquals("https://open.spotify.com/album/" + Esperanto.base62(new byte[16]), ref.link);
        assertEquals("the song's artist when the album names none", "Guest",
                Livewire.albumOfTrackEntity(trackEntity(false)).artist);
        assertNull(Livewire.albumOfTrackEntity(new byte[0]));
    }

    @Test
    public void readsAnArtistsNameFromSpotifysMetadata() throws Exception {
        Wire.Writer item = new Wire.Writer();
        item.message(1, named("Sleep"));
        Wire.Writer response = new Wire.Writer();
        response.message(1, item);
        assertEquals("Sleep", Livewire.artistName(response.toByteArray()));
    }

    @Test
    public void saysWhatLivewireKnowsAboutTheAlbum() throws Exception {
        List<String[]> missing = Livewire.albumRows(null);
        assertEquals("Not in LIVEWIRE yet", missing.get(0)[0]);

        List<String[]> rows = Livewire.albumRows(new JSONObject("{\"status\":\"listen\",\"rating\":null,"
                + "\"coach\":{\"date\":\"2026-12-01\",\"lane\":\"psych doom\",\"pitch\":\"Heavy and slow.\"}}"));
        assertArrayEquals(new String[] {"On your To hear list", "Not rated yet"}, rows.get(0));
        assertArrayEquals(new String[] {"Why the coach picked it", "psych doom. Heavy and slow."}, rows.get(1));

        List<String[]> rated = Livewire.albumRows(new JSONObject("{\"status\":\"owned\",\"rating\":8.5}"));
        assertArrayEquals(new String[] {"In your collection", "Your rating: 8.5"}, rated.get(0));
    }

    @Test
    public void readsScoresInHalves() {
        assertNull(Livewire.readScore(" "));
        assertEquals(7.5, Livewire.readScore("7,5"), 0);
        assertEquals(10.0, Livewire.readScore("10"), 0);
        assertTrue(Livewire.readScore("7.3").isNaN());
        assertTrue(Livewire.readScore("11").isNaN());
        assertTrue(Livewire.readScore("great").isNaN());
        assertEquals("8", Livewire.score(8.0));
        assertEquals("7.5", Livewire.score(7.5));
    }

    @Test
    public void listsTheNextShowThenTheLatestSeenThenTheAlbums() throws Exception {
        JSONObject answer = new JSONObject("{\"band\":{\"name\":\"Sleep\",\"genre\":\"Stoner Metal / Doom Metal\",\"about\":\"San Jose, US · 1990–\"},"
                + "\"shows\":[{\"date\":\"2019-05-01\",\"venue\":\"Carioca Club\",\"city\":\"São Paulo\",\"ticket\":\"attended\",\"rating\":9},"
                + "{\"date\":\"2023-03-02\",\"venue\":\"Fabrique\",\"city\":\"São Paulo\",\"ticket\":\"attended\",\"rating\":null},"
                + "{\"date\":\"2027-02-10\",\"venue\":\"Audio\",\"city\":\"São Paulo\",\"ticket\":\"purchased\",\"rating\":null}],"
                + "\"albums\":[{\"title\":\"Dopesmoker\",\"year\":2003,\"status\":\"owned\",\"rating\":10}]}");

        List<InfoSheet.Row> rows = Livewire.bandRows(answer, "2026-12-19");

        assertEquals(5, rows.size());
        assertEquals("Stoner Metal / Doom Metal", rows.get(0).title);
        assertEquals("San Jose, US · 1990–", rows.get(0).detail);
        assertTrue(rows.get(1).title.startsWith("Next: "));
        assertEquals("Audio, São Paulo · you have a ticket", rows.get(1).detail);
        assertEquals("Fabrique, São Paulo", rows.get(2).detail);
        assertEquals("Carioca Club, São Paulo · you gave it 9", rows.get(3).detail);
        assertEquals("Dopesmoker", rows.get(4).title);
        assertEquals("2003 · In your collection · 10", rows.get(4).detail);
    }

    @Test
    public void saysWhenItHasNothing() throws Exception {
        List<InfoSheet.Row> rows = Livewire.bandRows(new JSONObject("{\"band\":null,\"shows\":[],\"albums\":[]}"), "2026-12-19");
        assertEquals("Not in LIVEWIRE", rows.get(0).title);
        List<InfoSheet.Row> known = Livewire.bandRows(new JSONObject("{\"band\":{\"name\":\"X\",\"genre\":\"Doom\",\"about\":null},\"shows\":[],\"albums\":[]}"), "2026-12-19");
        assertEquals(2, known.size());
        assertEquals("Doom", known.get(0).title);
        assertNull(known.get(0).detail);
        assertEquals("Nothing here yet", known.get(1).title);
    }

    @Test
    public void sendsTheKeyOnlyOverHttps() {
        assertEquals("https://livewire.trevisan.dev", Livewire.cleanAddress(" https://livewire.trevisan.dev/ "));
        assertNull(Livewire.cleanAddress("http://livewire.trevisan.dev"));
        assertNull(Livewire.cleanAddress("https://livewire.trevisan.dev/api?x=1"));
    }
}
