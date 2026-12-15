package app.gtdial.lab;

import static org.junit.Assert.*;
import java.io.File;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class CommunityDialTest {
    @Test public void minuteMarksFollowTheModelGeometry() {
        assertEquals(3, 233 - DialCaptionRenderer.minuteMarkRadius(true));
        assertEquals(150, DialCaptionRenderer.minuteMarkRadius(false));
    }

    @Test public void requestedFacesPresentOnceOnEachWatch() throws Exception {
        String[] titles = {"08 · Clock Vorsin844", "09 · WatchPlus", "16 · Dim X Watch 2",
                "17 · Deep", "18 · Standart 02", "19 · Protocol"};
        for (String family : new String[]{"dynamic_dials", "neo_dials"}) {
            File file = new File("src/main/assets/" + family + "/catalog.json");
            JSONArray items = new JSONObject(new String(Files.readAllBytes(file.toPath()), java.nio.charset.StandardCharsets.UTF_8)).getJSONArray("items");
            for (String title : titles) {
                int matches = 0;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.getJSONObject(i);
                    if (!title.equals(item.getString("name"))) continue;
                    assertEquals("theme-" + title.substring(0, 2), item.getString("id"));
                    matches++;
                }
                assertEquals(family + " " + title, 1, matches);
            }
        }
    }
}
