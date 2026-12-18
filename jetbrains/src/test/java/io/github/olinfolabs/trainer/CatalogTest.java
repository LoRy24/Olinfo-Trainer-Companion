package io.github.olinfolabs.trainer;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CatalogTest {
    private static String fixture(String name) throws IOException {
        try (var stream = CatalogTest.class.getResourceAsStream("/" + name + ".html")) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Catalog catalog(List<String> paths) {
        return new Catalog(new SubmissionClient((path, session, headers, body) -> {
            paths.add(path);
            boolean profile = path.equals("/user/Fixture.User");
            assertEquals(profile ? null : "fixture", session);
            String html = path.equals("/tasks/terry/2")
                    ? "<nav><a href='/user/Fixture.User'>Profilo</a></nav><a href='/task/terry/new'>Nuovo</a>"
                    : fixture(profile ? "profile" : "catalog-scores");
            return new SubmissionClient.Response(200, Map.of(), html);
        }), "fixture");
    }

    @Test
    void separatesScoresFromTitlesAndIgnoresDifficultyColors() throws IOException {
        var client = catalog(new ArrayList<>());
        var page = client.search("", 1, false);
        assertEquals("Fixture.User", page.username());
        var tasks = page.tasks();
        assertEquals(List.of("Somma & differenza", "Sequenza 2", "Prima prova", "Mai provato"),
                tasks.stream().map(TrainingClient.Task::title).toList());
        assertEquals(new TrainingClient.Badge(100, 100, "green"), tasks.get(0).badge());
        assertEquals(new TrainingClient.Badge(80, 100, "lime"), tasks.get(1).badge());
        assertEquals(new TrainingClient.Badge(0, 100, "red"), tasks.get(2).badge());
        assertNull(tasks.get(3).badge());
        assertEquals("partial", Catalog.choose(tasks, 3, null).id());
        assertEquals("fresh", Catalog.choose(tasks, 3, "partial").id());
        assertNull(Catalog.choose(tasks.subList(0, 1), 0, null));
    }

    @Test
    void usesProfileToSelectDifficulty() throws IOException {
        assertEquals(0, Catalog.levelFor(new AccountData.Profile(0, 0, null)));
        assertEquals(3, Catalog.levelFor(new AccountData.Profile(275, 14, null)));
        assertEquals(9, Catalog.levelFor(new AccountData.Profile(1000000, 900, null)));
        var paths = new ArrayList<String>();
        var result = catalog(paths).suggest(false, "partial");
        assertEquals("fresh", result.tasks().getFirst().id());
        assertEquals(List.of("/tasks/1?unsolved=1&order=easiest", "/user/Fixture.User",
                "/tasks/1?unsolved=1&order=random&minDiff=3&maxDiff=4"), paths);
    }

    @Test
    void usesTerryMaximumAndChecksLaterPages() throws IOException {
        var client = catalog(new ArrayList<>());
        var tasks = client.search("", 1, true).tasks();
        assertEquals(new TrainingClient.Badge(17, 50, "orange"), tasks.get(1).badge());
        assertEquals("Frazioni", tasks.get(1).title());
        assertEquals(17, Catalog.choose(tasks, 3, null).badge().score());
        assertNull(Catalog.choose(tasks.subList(0, 1), 3, null));
        assertEquals("terry/new", client.suggest(true, null).tasks().getFirst().id());
    }

    @Test
    void expiredSessionFallsBackToPublicCatalog() throws IOException {
        var client = new Catalog(new SubmissionClient((path, session, headers, body) ->
                new SubmissionClient.Response(session == null ? 200 : 401, Map.of(), fixture("catalog"))), "expired");
        var result = client.suggest(false, null);
        assertEquals(1, result.tasks().size());
        assertTrue(result.reason().contains("Accedi"));
    }
}
