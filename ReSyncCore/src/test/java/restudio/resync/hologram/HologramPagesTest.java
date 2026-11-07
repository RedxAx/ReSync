package restudio.resync.hologram;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HologramPagesTest {
    @Test
    void sharedPlaybackPreservesInterruptedTransitionsAsBothViewsAdvance() {
        JsonObject resource = HologramDefinition.defaults("shared");
        JsonObject second = resource.getAsJsonArray("sections").get(0).getAsJsonObject().deepCopy();
        second.addProperty("id", "second");
        resource.getAsJsonArray("sections").add(second);
        resource.add("pages", JsonParser.parseString("""
            [{"id":"first","sections":["main"],"holdTicks":80,"transitionTicks":12,"transition":"depth"},
             {"id":"second","sections":["second"],"holdTicks":80,"transitionTicks":12,"transition":"slide"}]
            """));
        HologramDefinition definition = HologramDefinition.from(resource);
        HologramPages author = new HologramPages(definition);
        HologramPages viewer = new HologramPages(definition);
        author.switchTo("second", 0);
        author.update(4);
        author.switchTo("first", 4);
        HologramPages.Playback playback = author.playback();
        viewer.restore(playback, 4);

        for (int tick : new int[]{4, 8, 20}) {
            author.update(tick);
            viewer.update(tick);
            assertEquals(author.section("main"), viewer.section("main"));
            assertEquals(author.section("second"), viewer.section("second"));
        }
        viewer.restore(playback, 8);
        author.restore(playback, 8);
        assertEquals(author.section("main"), viewer.section("main"));
    }
}
