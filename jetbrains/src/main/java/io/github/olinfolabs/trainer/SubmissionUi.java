package io.github.olinfolabs.trainer;

import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.ide.BrowserUtil;
import com.intellij.ide.impl.TrustedProjects;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationAction;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.wm.WindowManager;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.util.ui.FormBuilder;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.jetbrains.annotations.NotNull;

import java.awt.Component;
import javax.swing.JComponent;
import javax.swing.SwingUtilities;
import javax.swing.Action;
import javax.swing.AbstractAction;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

@Service(Service.Level.PROJECT)
public final class SubmissionUi implements Disposable {
    private static final CredentialAttributes SESSION = new CredentialAttributes("Olinfo Trainer Companion / training.olinfo.it");
    private static final CopyOnWriteArrayList<Runnable> sessionListeners = new CopyOnWriteArrayList<>();

    static void onSessionChange(Disposable lifetime, Runnable listener) {
        sessionListeners.add(listener);
        Disposer.register(lifetime, () -> sessionListeners.remove(listener));
    }

    static String session() { return PasswordSafe.getInstance().getPassword(SESSION); }

    private static void storeSession(String session) {
        PasswordSafe.getInstance().setPassword(SESSION, session);
        SwingUtilities.invokeLater(() -> sessionListeners.forEach(Runnable::run));
    }

    private record Pending(String task, String id, String session, long until) {}
    private record TerrySubmission(String id, TerryClient.Report report) {}
    record Snapshot(String text, String tooltip, String color) {}
    record Problem(ProjectLink link, String title, String mode, SubmissionClient.Results results,
                   boolean waiting, boolean signedOut, String message) {}
    record Account(String user, AccountData.Profile profile, BufferedImage photo, Integer rank,
                   boolean ranking, boolean signedOut, String message) {}

    private final Project project;
    private final SubmissionClient api = new SubmissionClient();
    private final TerryClient terry = new TerryClient(api, TrainingClient::download);
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private final java.util.concurrent.ScheduledFuture<?> timer;
    private final AtomicBoolean loadingAccount = new AtomicBoolean();
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    private volatile Snapshot snapshot = new Snapshot("", "", "");
    private volatile Problem problem;
    private volatile Account account;
    private volatile String accountSession;
    private volatile long rankUntil;
    private volatile long nextAccount;
    private volatile long accountGeneration;
    private volatile boolean accountVisible;
    private volatile Pending pending;
    private volatile boolean needsLogin;
    private boolean submitting;
    private volatile long nextRefresh;
    private volatile boolean disposed;
    private boolean working;

    public SubmissionUi(Project project) {
        this.project = project;
        timer = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(
                () -> {
                    refresh(false);
                    if (accountVisible && System.currentTimeMillis() >= nextAccount) refreshAccount();
                }, 1, 5, TimeUnit.SECONDS);
    }

    Snapshot snapshot() { return snapshot; }
    Problem problem() { return problem; }
    Account account() { return account; }
    boolean submitting() { return submitting; }
    String pendingId() {
        var tracked = pending;
        return tracked == null || System.currentTimeMillis() >= tracked.until() ? null : tracked.id();
    }

    void listen(Disposable lifetime, Runnable listener) {
        listeners.add(listener);
        Disposer.register(lifetime, () -> listeners.remove(listener));
        listener.run();
    }

    private ProjectLink projectLink() throws IOException {
        String base = project.getBasePath();
        return base == null || !TrustedProjects.isTrusted(project) ? null : ProjectLink.read(Path.of(base));
    }

    void refresh(boolean immediate) {
        if (immediate) nextRefresh = 0;
        if (disposed || System.currentTimeMillis() < nextRefresh || !refreshing.compareAndSet(false, true)) return;
        AppExecutorUtil.getAppExecutorService().execute(() -> {
            ProjectLink link = null;
            String title = null;
            String mode = null;
            try {
                nextRefresh = System.currentTimeMillis() + 45_000;
                link = projectLink();
                if (link == null) {
                    problem = null;
                    publish(new Snapshot("", "", ""));
                    return;
                }
                Problem previous = problem;
                if (previous != null && previous.link().task().equals(link.task()) && previous.title() != null) {
                    title = previous.title();
                    mode = previous.mode();
                } else {
                    try {
                        var meta = TrainingClient.taskPage(api.page("/task/" + link.task(), null), link.task());
                        title = meta.title();
                        mode = meta.mode();
                    } catch (IOException ignored) {
                        // The task ID still identifies the project if metadata is unavailable.
                    }
                }
                String session = PasswordSafe.getInstance().getPassword(SESSION);
                var result = api.results(link.task(), session);
                needsLogin = false;
                if (!session.equals(accountSession) && System.currentTimeMillis() >= nextAccount) refreshAccount();
                Pending tracking = pending;
                boolean same = tracking != null && tracking.task().equals(link.task()) && tracking.session().equals(session);
                var latest = same ? result.rows().stream().filter(row -> row.id().equals(tracking.id())).findFirst().orElse(null)
                        : result.rows().stream().findFirst().orElse(null);
                boolean waiting = latest == null ? same && System.currentTimeMillis() < tracking.until() : latest.pending();
                if (waiting && (!same || System.currentTimeMillis() < tracking.until())) {
                    nextRefresh = System.currentTimeMillis() + 5_000;
                }
                if (same && latest != null && !latest.pending()) {
                    pending = null;
                    if (accountVisible) refreshAccount();
                } else if (same && latest == null && !waiting) pending = null;
                String best = result.scoreLabel();
                String tooltip = link.task() + " · Miglior punteggio: " + best
                        + (latest == null ? "" : " · Ultimo invio #" + latest.id() + " · " + latest.outcome());
                String color = result.rows().isEmpty() && !waiting ? "red" : result.best() == null ? "" : result.rows().stream()
                        .filter(row -> result.best().equals(row.score()))
                        .findFirst().map(row -> AccountData.scoreColor(row.score(), row.color())).orElse("");
                problem = new Problem(link, title, mode, result, waiting, false, null);
                publish(new Snapshot("Olinfo " + best, tooltip, color));
            } catch (SubmissionClient.LoginRequired exception) {
                needsLogin = true;
                if (accountSession != null) clearAccount();
                if (link != null) problem = new Problem(link, title, mode, null, false, true, null);
                publish(new Snapshot("Olinfo · Accedi", exception.getMessage(), ""));
            } catch (Exception exception) {
                problem = link == null ? null : new Problem(link, title, mode, null, false, false, message(exception));
                publish(new Snapshot("Olinfo · Errore", message(exception), ""));
            } finally {
                refreshing.set(false);
            }
        });
    }

    private void publish(Snapshot value) {
        if (disposed) return;
        snapshot = value;
        notifyViews();
    }

    private void notifyViews() {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (disposed || project.isDisposed()) return;
            var bar = WindowManager.getInstance().getStatusBar(project);
            if (bar != null) bar.updateWidget(OlinfoScoreWidget.ID);
            for (Runnable listener : listeners) listener.run();
        });
    }

    private void refreshAccount() {
        if (disposed || !loadingAccount.compareAndSet(false, true)) return;
        long generation = accountGeneration;
        nextAccount = System.currentTimeMillis() + 25_000;
        AppExecutorUtil.getAppExecutorService().execute(() -> {
            try {
                String session = PasswordSafe.getInstance().getPassword(SESSION);
                if (session == null) throw new SubmissionClient.LoginRequired();
                Account previous = session.equals(accountSession) ? account : null;
                String username = previous == null ? null : previous.user();
                if (username == null) username = AccountData.username(api.page("/", session));
                if (username == null) throw new SubmissionClient.LoginRequired();
                var metrics = AccountData.profile(api.page("/user/" + username, null));
                boolean samePhoto = previous != null && previous.profile() != null
                        && java.util.Objects.equals(previous.profile().avatar(), metrics.avatar());
                var photo = samePhoto ? previous.photo() : AccountData.photo(metrics.avatar());
                boolean pointsChanged = previous == null || previous.profile() == null
                        || previous.profile().points() != metrics.points();
                if (pointsChanged) rankUntil = 0;
                boolean updateRank = accountVisible && (pointsChanged || System.currentTimeMillis() >= rankUntil);
                if (generation != accountGeneration || disposed) return;
                accountSession = session;
                account = new Account(username, metrics, photo, updateRank || pointsChanged ? null : previous.rank(),
                        updateRank && metrics.points() > 0, false, null);
                notifyViews();
                if (updateRank && metrics.points() > 0) {
                    Integer rank;
                    try {
                        rank = AccountData.rank(location -> api.page(location, null), username, metrics.points());
                    } catch (IOException ignored) {
                        rank = null;
                    }
                    if (generation != accountGeneration || disposed) return;
                    account = new Account(username, metrics, photo, rank, false, false, null);
                    rankUntil = System.currentTimeMillis() + (rank == null ? 60_000 : 180_000);
                }
            } catch (Exception exception) {
                if (generation == accountGeneration) {
                    account = new Account(null, null, null, null, false,
                            exception instanceof SubmissionClient.LoginRequired, message(exception));
                }
            } finally {
                loadingAccount.set(false);
                if (generation == accountGeneration && !disposed) notifyViews();
            }
        });
    }

    private void clearAccount() {
        ++accountGeneration;
        account = null;
        accountSession = null;
        rankUntil = 0;
        nextAccount = 0;
    }

    private void resetAccount() {
        clearAccount();
        if (accountVisible) refreshAccount();
        notifyViews();
    }

    void login() { promptLogin(session -> refresh(true)); }

    private void promptLogin(Consumer<String> continuation) {
        if (working) return;
        var operation = loginOperation(project, api);
        if (operation == null) return;
        run("Accesso a Training Olinfo", operation, session -> {
            pending = null;
            needsLogin = false;
            resetAccount();
            continuation.accept(session);
        });
    }

    static Callable<String> loginOperation(Project project, SubmissionClient api) {
        String username = Messages.showInputDialog(project, "Username o email di Training Olinfo", "Accedi a Training Olinfo", null);
        if (username == null || username.isBlank()) return null;
        String password = Messages.showPasswordDialog(project, "Password di Training Olinfo", "Accedi a Training Olinfo", null);
        if (password == null || password.isEmpty()) return null;
        return () -> {
            String session = api.login(username.strip(), password);
            storeSession(session);
            return session;
        };
    }

    void logout() {
        run("Uscita da Olinfo", () -> {
            storeSession(null);
            return null;
        }, ignored -> {
            pending = null;
            resetAccount();
            refresh(true);
        });
    }

    void submit() {
        if (working) return;
        ProjectLink link;
        try {
            link = projectLink();
            if (link == null) throw new IOException("Apri un progetto Olinfo attendibile con olinfo.xml.");
            if (link.source() == null) throw new IOException("Questo problema richiede un invio di soli output dal sito.");
        } catch (IOException exception) {
            showError(exception);
            return;
        }
        run("Controllo sessione Olinfo", () -> PasswordSafe.getInstance().getPassword(SESSION), session -> {
            if (session == null || needsLogin) promptLogin(value -> confirmAndSend(link, value));
            else confirmAndSend(link, session);
        });
    }

    private void confirmAndSend(ProjectLink link, String session) {
        var current = problem;
        String title = current != null && current.link().task().equals(link.task()) ? current.title() : null;
        if (!confirmSubmission(link, title)) return;
        var file = LocalFileSystem.getInstance().findFileByNioFile(link.root().resolve(link.source()));
        if (file != null) {
            var manager = FileDocumentManager.getInstance();
            var document = manager.getCachedDocument(file);
            if (document != null) {
                manager.saveDocument(document);
                if (manager.isDocumentUnsaved(document)) {
                    showError(new IOException("Salva il sorgente prima dell’invio."));
                    return;
                }
            }
        }
        submitting = true;
        notifyViews();
        if (ProjectLink.isTerry(link.task())) {
            sendTerry(link, session);
            return;
        }
        run("Invio della soluzione a Olinfo", () -> api.submit(link, link.readSource(), session), id -> {
            pending = new Pending(link.task(), id, session, System.currentTimeMillis() + 120_000);
            NotificationGroupManager.getInstance().getNotificationGroup("Olinfo Trainer")
                    .createNotification("Training Olinfo ha ricevuto l’invio #" + id + ".", NotificationType.INFORMATION)
                    .notify(project);
            refresh(true);
        });
    }

    private void sendTerry(ProjectLink link, String session) {
        run("Esecuzione e invio Territoriali", () -> {
            var indicator = ProgressManager.getInstance().getProgressIndicator();
            Consumer<String> progress = text -> { if (indicator != null) indicator.setText2(text); };
            byte[] source = link.readSource();
            var result = TerryRunner.run(link, source, () -> terry.input(link.task(), session), progress,
                    Path.of(PathManager.getBinPath(), "mingw", "bin"));
            progress.accept("Caricamento di sorgente e output…");
            String id = terry.submit(link, result.input(), source, result.output(), session);
            try {
                return new TerrySubmission(id, terry.result(link.task(), id, session));
            } catch (IOException exception) {
                return new TerrySubmission(id, null);
            }
        }, submission -> {
            var report = submission.report();
            String id = submission.id();
            String summary = report == null ? "Training Olinfo ha ricevuto l’invio #" + id.split("-", 2)[0] + "." : report.summary();
            var notification = NotificationGroupManager.getInstance().getNotificationGroup("Olinfo Trainer")
                    .createNotification(summary, NotificationType.INFORMATION);
            notification.addAction(NotificationAction.createSimple("Vedi dettagli", () -> {
                if (report == null) loadTerryReport(link.task(), id);
                else showTerryReport(link.task(), id, report);
            }));
            notification.notify(project);
            refresh(true);
            if (accountVisible) refreshAccount();
        });
    }

    void openSubmission(String id) {
        var current = problem;
        if (current == null) return;
        if (ProjectLink.isTerry(current.link().task())) loadTerryReport(current.link().task(), id);
        else openTask("/submissions/" + id);
    }

    private void loadTerryReport(String task, String id) {
        run("Dettagli della valutazione Territoriali", () -> terry.result(task, id, PasswordSafe.getInstance().getPassword(SESSION)),
                report -> showTerryReport(task, id, report));
    }

    private void showTerryReport(String task, String id, TerryClient.Report report) {
        new DialogWrapper(project) {
            {
                setTitle("Territoriali · " + report.summary());
                setOKButtonText("Chiudi");
                init();
            }

            @Override protected Action @NotNull [] createActions() {
                return new Action[]{new AbstractAction("Apri invio su Training") {
                    @Override public void actionPerformed(java.awt.event.ActionEvent event) {
                        BrowserUtil.browse(TrainingClient.ORIGIN + "/task/" + task + "/submissions/" + id);
                    }
                }, getOKAction()};
            }

            @Override protected JComponent createCenterPanel() {
                var message = new StringBuilder();
                if (report.cases().isEmpty()) message.append("Nessun caso valutato.\n");
                for (var item : report.cases()) {
                    message.append("Case #").append(item.number()).append(" · ").append(item.outcome());
                    if (!item.detail().isBlank()) message.append(" · ").append(item.detail());
                    message.append('\n');
                }
                if (!report.notes().isEmpty()) message.append('\n').append(String.join("\n", report.notes()));
                var results = new JBTextArea(message.toString(), Math.clamp(report.cases().size() + 2, 8, 22), 62);
                results.setEditable(false);
                results.setLineWrap(true);
                results.setWrapStyleWord(true);
                results.setCaretPosition(0);
                return new JBScrollPane(results);
            }
        }.show();
    }

    private boolean confirmSubmission(ProjectLink link, String title) {
        boolean regional = ProjectLink.isTerry(link.task());
        return new DialogWrapper(project) {
            {
                setTitle(regional ? "Esegui e invia la soluzione Territoriali" : "Invia soluzione");
                setOKButtonText(regional ? "Esegui e invia" : "Invia a Training");
                setCancelButtonText("Annulla");
                init();
            }

            @Override protected JComponent createCenterPanel() {
                var task = new JBLabel(title == null ? link.task() : title + " (" + link.task() + ")");
                task.putClientProperty("html.disable", true);
                return FormBuilder.createFormBuilder()
                        .addLabeledComponent("Problema", task)
                        .addLabeledComponent("Sorgente", new JBLabel(link.source()))
                        .addLabeledComponent("Linguaggio", new JBLabel(TrainingClient.languageLabel(link.language())))
                        .addComponent(new JBLabel(regional ? "L’IDE scaricherà l’input, eseguirà il sorgente salvato e invierà i due file."
                                : "Le modifiche al sorgente saranno salvate prima dell’invio."), 12)
                        .getPanel();
            }
        }.showAndGet();
    }

    void menu(Component anchor) {
        if (disposed || !anchor.isShowing()) return;
        var panel = new OlinfoDashboard.AccountPanel(this);
        var popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, null)
                .setTitle("Account Olinfo").setMovable(true).setRequestFocus(true).createPopup();
        listen(popup, panel::render);
        accountVisible = true;
        Disposer.register(popup, () -> accountVisible = false);
        var point = anchor.getLocationOnScreen();
        var size = panel.getPreferredSize();
        point.translate(anchor.getWidth() - size.width, -size.height - 36);
        popup.showInScreenCoordinates(anchor, point);
        refreshAccount();
    }

    void openProfile() {
        Account current = account;
        if (current != null && current.user() != null) BrowserUtil.browse(TrainingClient.ORIGIN + "/user/" + current.user());
    }

    void openTask(String suffix) {
        Problem current = problem;
        if (current != null) BrowserUtil.browse(TrainingClient.ORIGIN + "/task/" + current.link().task() + suffix);
    }

    private <T> void run(String title, Callable<T> operation, Consumer<T> success) {
        if (disposed || working) return;
        working = true;
        new Task.Backgroundable(project, title, false) {
            private T result;
            private Exception error;

            @Override public void run(@NotNull ProgressIndicator indicator) {
                try { result = operation.call(); } catch (Exception exception) { error = exception; }
            }

            @Override public void onSuccess() {
                clearProgress();
                if (disposed) return;
                if (error == null) success.accept(result);
                else {
                    if (error instanceof SubmissionClient.LoginRequired) {
                        needsLogin = true;
                        clearAccount();
                        refresh(true);
                    }
                    showError(error);
                }
                notifyViews();
            }

            @Override public void onCancel() {
                clearProgress();
                if (!disposed) notifyViews();
            }

            @Override public void onThrowable(@NotNull Throwable failure) {
                clearProgress();
                if (!disposed) {
                    notifyViews();
                    Messages.showErrorDialog(project, "Operazione interrotta (" + failure.getClass().getSimpleName()
                            + "). I dettagli sono nel log dell’IDE.", "Olinfo Trainer");
                }
                super.onThrowable(failure);
            }

            private void clearProgress() {
                working = false;
                submitting = false;
            }
        }.queue();
    }

    private void showError(Exception exception) {
        Messages.showErrorDialog(project, message(exception), "Olinfo Trainer");
    }

    private static String message(Exception exception) {
        return exception.getMessage() == null ? "Operazione non riuscita." : exception.getMessage();
    }

    @Override public void dispose() {
        disposed = true;
        timer.cancel(false);
    }
}
