package io.github.olinfolabs.trainer;

import io.github.olinfolabs.trainer.TrainingClient.SearchPage;
import io.github.olinfolabs.trainer.TrainingClient.Task;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

final class Catalog {
    private final SubmissionClient api;
    private final String session;

    Catalog(SubmissionClient api, String session) {
        this.api = api;
        this.session = session;
    }

    SearchPage search(String query, int page, boolean regional) throws IOException {
        return read(TrainingClient.searchPath(query, page, regional), page, regional);
    }

    private SearchPage read(String path, int page, boolean regional) throws IOException {
        String html;
        try {
            html = api.page(path, session);
        } catch (SubmissionClient.LoginRequired expired) {
            if (session == null) throw expired;
            html = api.page(path, null);
        }
        return TrainingClient.searchPage(html, page, regional);
    }

    // Keep the ten half-star levels in sync with vscode/src/catalog.js.
    static int levelFor(AccountData.Profile profile) {
        double experience = 1 + profile.solved() / 3.0 + profile.points() / 100.0;
        return Math.min(9, Math.getExponent(experience));
    }

    static Task choose(List<Task> tasks, int level, String previous) {
        var candidates = tasks.stream().filter(Task::unsolved).toList();
        var others = candidates.stream().filter(task -> !task.id().equals(previous)).toList();
        var pool = others.isEmpty() ? candidates : others;
        var partial = pool.stream().filter(task -> task.badge() != null)
                .max(Comparator.comparingDouble(task -> task.badge().fraction())).orElse(null);
        if (partial != null && partial.badge().fraction() >= 0.8 - level * 0.05) return partial;
        var fresh = pool.stream().filter(task -> task.badge() == null).toList();
        return fresh.isEmpty() ? partial : fresh.get(ThreadLocalRandom.current().nextInt(fresh.size()));
    }

    SearchPage suggest(boolean regional, String previous) throws IOException {
        var first = read(regional ? "/tasks/terry/1" : "/tasks/1?unsolved=1&order=easiest", 1, regional);
        String user = first.username();
        int level = user == null ? 0 : levelFor(AccountData.profile(api.page("/user/" + user, null)));
        var tasks = new ArrayList<>(first.tasks());
        boolean targeted = false;
        if (regional && user != null) {
            var current = first;
            for (int page = 2; current.hasNext() && page <= 10; page++) {
                current = read("/tasks/terry/" + page, page, true);
                if (!user.equals(current.username())) throw new SubmissionClient.LoginRequired();
                tasks.addAll(current.tasks());
            }
        } else if (level > 0) {
            var result = read("/tasks/1?unsolved=1&order=random&minDiff=" + level + "&maxDiff=" + (level + 1), 1, false);
            if (!user.equals(result.username())) throw new SubmissionClient.LoginRequired();
            if (result.tasks().stream().anyMatch(Task::unsolved)) {
                tasks = new ArrayList<>(result.tasks());
                targeted = true;
            }
        }
        Task task = choose(tasks, level, previous);
        String reason;
        if (user == null) reason = "Accedi per un suggerimento personalizzato.";
        else if (task == null) reason = "Nessun problema da completare in questo formato.";
        else if (task.badge() != null) reason = "Riparti dal tuo miglior punteggio.";
        else if (targeted) reason = "Difficoltà consigliata · " + (level + 1) / 2.0 + " / 5 stelle";
        else reason = "Un problema che non hai ancora provato.";
        return new SearchPage(task == null ? List.of() : List.of(task), false, user, reason);
    }
}
