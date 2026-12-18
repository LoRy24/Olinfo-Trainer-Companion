const vscode = require('vscode');
const path = require('node:path');
const { isTerry, readProject, readSource } = require('./project-link');
const { LoginRequired, SubmissionClient, origin, terryId } = require('./submission-client');
const { TerryClient } = require('./terry-client');
const { runTerry } = require('./terry-runner');
const { scoreColor } = require('./account');
const { catalog } = require('./catalog');
const { TrainingClient, taskPage, languageLabel } = require('./training');

const palette = { red: '#f87171', orange: '#fb923c', yellow: '#facc15', lime: '#a3e635', green: '#4ade80' };

const key = 'olinfo.training.session';
const historyPath = link => origin + '/task/' + link.task + '/submissions';
const errorMessage = error => error instanceof Error ? error.message : 'Operazione non riuscita.';

function registerSubmissions(context, onChange, openAccount, onSessionChange) {
  const api = new SubmissionClient();
  const training = new TrainingClient();
  const terry = new TerryClient(api, (url, limit) => training.read(url, limit));
  const item = vscode.window.createStatusBarItem('olinfoTrainer.score', vscode.StatusBarAlignment.Right, 30);
  const indicator = vscode.window.createStatusBarItem('olinfoTrainer.indicator', vscode.StatusBarAlignment.Right, 29.99);
  const upload = vscode.window.createStatusBarItem('olinfoTrainer.upload', vscode.StatusBarAlignment.Right, 29.98);
  item.name = 'Account e punteggio Olinfo';
  item.command = 'olinfoTrainer.submissionMenu';
  indicator.name = 'Colore del punteggio Olinfo';
  indicator.text = '$(primitive-dot)';
  indicator.command = item.command;
  upload.name = 'Invia soluzione Olinfo';
  let working = false;
  let uploading = false;
  let refreshId = 0;
  let nextRefresh = 0;
  let needsLogin = false;
  let activeRoot;
  const monitored = new Map();
  let current;
  let account;
  let accountVisible = false;
  let accountRequest = 0;
  let nextAccount = 0;
  let cachedSession;
  let accountBusy = false;
  let problemMeta;
  let tooltipText;
  const publish = () => {
    if (tooltipText && account?.avatar) {
      const tooltip = new vscode.MarkdownString();
      const avatar = account.avatar.replaceAll('|', '%7C').replaceAll('>', '%3E').replaceAll('<', '%3C');
      tooltip.appendMarkdown('![Foto profilo](<' + avatar + '|width=32,height=32>) ');
      tooltip.appendText('@' + account.username + '\n\n' + tooltipText);
      item.tooltip = tooltip;
    } else {
      item.tooltip = tooltipText;
    }
    const color = palette[current?.color];
    if (color) {
      indicator.color = color;
      indicator.tooltip = 'Miglior punteggio Olinfo · ' + current.best;
      indicator.show();
    } else {
      indicator.hide();
    }
    if (current?.source) {
      const tracking = monitored.get(activeRoot);
      const waiting = current.waiting || (tracking && Date.now() < tracking.until);
      upload.text = uploading || waiting ? '$(loading~spin)' : '$(cloud-upload)';
      upload.command = uploading || waiting ? undefined : 'olinfoTrainer.submit';
      upload.tooltip = uploading ? 'Invio in corso' : waiting ? 'Valutazione in corso su Training Olinfo'
        : isTerry(current.task) ? 'Esegui e invia a Training Olinfo' : 'Invia soluzione a Training Olinfo';
      upload.accessibilityInformation = { label: upload.tooltip };
      upload.show();
    } else {
      upload.hide();
    }
    onChange({ problem: current && { ...current, uploading }, account });
  };

  async function refreshAccount(force = false) {
    if (accountBusy || (!force && (!accountVisible || Date.now() < nextAccount))) return;
    accountBusy = true;
    const id = ++accountRequest;
    nextAccount = Date.now() + 25_000;
    try {
      const session = await context.secrets.get(key);
      const previous = session === cachedSession && account?.username ? account : undefined;
      const username = previous?.username || await api.username(session);
      const details = await api.profile(username);
      if (id !== accountRequest) return;
      cachedSession = session;
      const pointsChanged = !previous || previous.points !== details.points;
      const rankUntil = pointsChanged ? 0 : previous.rankUntil;
      const updateRank = accountVisible && Date.now() >= rankUntil;
      account = { username, ...details, rank: pointsChanged || updateRank ? undefined : previous.rank,
        rankUntil: updateRank ? Date.now() + 180_000 : rankUntil, ranking: updateRank && details.points > 0 };
      publish();
      if (updateRank && details.points > 0) {
        const rank = await api.rank(username, details.points).catch(() => undefined);
        if (id !== accountRequest) return;
        account = { ...account, rank, ranking: false,
          rankUntil: rank === undefined ? Date.now() + 60_000 : account.rankUntil };
      }
    } catch (error) {
      if (id !== accountRequest) return;
      account = { signedOut: error instanceof LoginRequired, error: errorMessage(error) };
    } finally {
      accountBusy = false;
      if (id === accountRequest) publish();
    }
  }

  const setProblem = value => { current = value; publish(); };

  function rootFolder() {
    const editor = vscode.window.activeTextEditor?.document.uri;
    const selected = editor && vscode.workspace.getWorkspaceFolder(editor);
    const folder = selected || (vscode.workspace.workspaceFolders?.length === 1 && vscode.workspace.workspaceFolders[0]);
    return folder?.uri.scheme === 'file' ? folder : undefined;
  }

  async function project() {
    if (!vscode.workspace.isTrusted) return undefined;
    const folder = rootFolder();
    return folder && readProject(folder.uri.fsPath);
  }

  async function refresh(force = false) {
    if (!force && Date.now() < nextRefresh) return;
    nextRefresh = Date.now() + 45_000;
    const id = ++refreshId;
    let problem;
    try {
      const link = await project();
      if (id !== refreshId) return;
      if (!link) {
        tooltipText = undefined;
        item.hide();
        setProblem(undefined);
        return;
      }
      if (problemMeta?.task !== link.task || !problemMeta.title) {
        const meta = await api.page('/task/' + link.task).then(html => taskPage(html, link.task)).catch(() => undefined);
        if (id !== refreshId) return;
        problemMeta = { task: link.task, title: meta?.title, mode: meta?.mode };
      }
      problem = { ...problemMeta, language: link.language, source: link.source };
      tooltipText = link.task + ' · Apri account Olinfo';
      const session = await context.secrets.get(key);
      if (id !== refreshId) return;
      if (!session) {
        needsLogin = true;
        item.text = '$(sign-in) Olinfo';
        item.show();
        setProblem({ ...problem, signedOut: true });
        return;
      }
      const result = await api.results(link.task, session);
      if (id !== refreshId) return;
      needsLogin = false;
      if (session !== cachedSession && Date.now() >= nextAccount) void refreshAccount(true);
      const previous = monitored.get(link.root);
      const tracked = previous && result.rows.find(row => row.id === previous.id);
      const expired = previous && Date.now() >= previous.until;
      const submission = tracked || (!previous || expired ? result.rows[0] : undefined);
      const waiting = (previous && !tracked && !expired) || submission?.pending;
      if (waiting && (!previous || Date.now() < previous.until)) nextRefresh = Date.now() + 5_000;
      if (tracked && !tracked.pending) {
        monitored.delete(link.root);
        void vscode.window.showInformationMessage('Olinfo #' + tracked.id + ' · ' + tracked.outcome
          + (tracked.score !== undefined ? ' pt' : ''));
        if (accountVisible) void refreshAccount(true);
      } else if (expired && !tracked) {
        monitored.delete(link.root);
      }
      const bestRow = result.rows.find(row => row.score !== undefined && row.score === result.best);
      const best = result.rows.length === 0 ? '0 su 0' : result.best === undefined ? '—'
        : (bestRow?.maxScore === undefined ? result.best : bestRow.outcome) + ' pt';
      const color = result.rows.length === 0 && !waiting ? 'red'
        : result.rows.find(row => row.score !== undefined && row.score === result.best)?.color ?? scoreColor(result.best);
      item.text = '$(account) Olinfo ' + best;
      tooltipText = link.task + ' · Miglior punteggio: ' + best
        + (submission ? '\nUltimo invio #' + submission.id + ' · ' + submission.outcome : '');
      item.show();
      const rows = result.rows.slice(0, 20).map(row => ({ ...row, color: row.color ?? scoreColor(row.score) }));
      setProblem({ ...problem, color, best, waiting: !!waiting, rows });
    } catch (error) {
      if (id !== refreshId) return;
      if (error instanceof LoginRequired) {
        needsLogin = true;
        if (account?.username) {
          account = { signedOut: true, error: errorMessage(error) };
          cachedSession = undefined;
          ++accountRequest;
        }
      }
      item.text = error instanceof LoginRequired ? '$(sign-in) Olinfo' : '$(warning) Olinfo';
      tooltipText = errorMessage(error);
      item.show();
      setProblem(problem && { ...problem, signedOut: error instanceof LoginRequired, error: errorMessage(error) });
    }
  }

  async function login() {
    const username = await vscode.window.showInputBox({
      title: 'Accedi a Training Olinfo', prompt: 'Username o email', ignoreFocusOut: true,
      validateInput: value => value.trim() ? undefined : 'Inserisci username o email.',
    });
    if (!username?.trim()) return undefined;
    const password = await vscode.window.showInputBox({
      title: 'Accedi a Training Olinfo', prompt: 'Password di Training Olinfo', password: true, ignoreFocusOut: true,
    });
    if (!password) return undefined;
    const session = await vscode.window.withProgress({ location: vscode.ProgressLocation.Notification, title: 'Accesso a Training Olinfo…' },
      () => api.login(username.trim(), password));
    await context.secrets.store(key, session);
    needsLogin = false;
    monitored.clear();
    return session;
  }

  async function submit() {
    const link = await project();
    if (!link) throw new Error('Apri un progetto Olinfo attendibile con olinfo.xml.');
    if (!link.source) throw new Error('Questo problema richiede un invio di soli output dal sito.');
    let session = await context.secrets.get(key);
    if (!session || needsLogin) session = await login();
    if (!session) return;
    const title = problemMeta?.task === link.task && problemMeta.title;
    const task = title ? title + ' (' + link.task + ')' : link.task;
    const regional = isTerry(link.task);
    const confirmed = await vscode.window.showInformationMessage(regional
      ? 'Eseguire e inviare la soluzione Territoriali?' : 'Inviare la soluzione a Training Olinfo?', {
      modal: true,
      detail: task + '\n' + link.source + ' · ' + languageLabel(link.language)
        + (regional ? '\n\nL’IDE scaricherà l’input, eseguirà il sorgente salvato e invierà i due file.'
          : '\n\nLe modifiche al sorgente saranno salvate prima dell’invio.'),
    }, 'Invia a Training');
    if (confirmed !== 'Invia a Training') return;
    uploading = true;
    publish();
    const uri = vscode.Uri.file(link.root);
    const sourceUri = vscode.Uri.joinPath(uri, link.source);
    const editor = vscode.workspace.textDocuments.find(doc => doc.uri.toString() === sourceUri.toString());
    if (editor?.isDirty && !await editor.save()) throw new Error('Salva il sorgente prima dell’invio.');
    const source = await readSource(link);
    const id = await vscode.window.withProgress({ location: vscode.ProgressLocation.Notification, title: 'Invio della soluzione a Olinfo…' },
      async progress => {
        if (!regional) return api.submit(link, source, session);
        const runtimes = link.language === 'java' && vscode.workspace.getConfiguration('java', uri).get('configuration.runtimes');
        const jdk = Array.isArray(runtimes) && runtimes.find(item =>
          item?.default && typeof item.path === 'string' && path.isAbsolute(item.path))?.path;
        const { input, output } = await runTerry(link, source, () => terry.input(link.task, session),
          message => progress.report({ message }), jdk);
        progress.report({ message: 'Caricamento di sorgente e output…' });
        return terry.submit(link, input, source, output, session);
      });
    if (regional) {
      const result = await terry.result(link.task, id, session).catch(() => undefined);
      const summary = result
        ? result.score + '/' + result.maxScore + ' punti · ' + (result.cases.length
          ? result.cases.filter(item => item.outcome === 'Corretto').length + '/' + result.cases.length + ' casi corretti'
          : 'Nessun caso valutato')
        : 'Olinfo ha ricevuto l’invio #' + id.split('-')[0] + '.';
      void vscode.window.showInformationMessage(summary, 'Vedi dettagli').then(choice => {
        if (choice === 'Vedi dettagli') void run(() => showTerryResult(link, id, session, result));
      });
      if (accountVisible) void refreshAccount(true);
    } else {
      monitored.set(link.root, { id, until: Date.now() + 120_000 });
      void vscode.window.showInformationMessage('Olinfo ha ricevuto l’invio #' + id + '.');
    }
    await refresh(true);
  }

  async function showTerryResult(link, id, session, cached) {
    const result = cached ?? await terry.result(link.task, id, session);
    const rows = result.cases.map(item => ({ label: 'Case #' + item.number + ' · ' + item.outcome, detail: item.detail }));
    if (!rows.length) rows.push({ label: 'Nessun caso valutato' });
    rows.push(...result.notes.map(note => ({ label: note })));
    const web = { label: '$(link-external) Apri invio su Training', web: true };
    const picked = await vscode.window.showQuickPick([...rows, web], {
      title: 'Territoriali · ' + result.score + '/' + result.maxScore + ' punti',
      placeHolder: 'Filtra per caso o esito',
      matchOnDetail: true,
    });
    if (picked?.web) await vscode.env.openExternal(vscode.Uri.parse(historyPath(link) + '/' + id));
  }

  async function run(operation) {
    if (working) return;
    working = true;
    try {
      await operation();
    } catch (error) {
      if (error instanceof LoginRequired) {
        needsLogin = true;
        void refresh(true);
      }
      void vscode.window.showErrorMessage(errorMessage(error));
    } finally {
      working = false;
      if (uploading) {
        uploading = false;
        publish();
      }
    }
  }

  const commands = {
    login: () => run(async () => { if (await login()) await refresh(true); }),
    logout: () => run(async () => { await context.secrets.delete(key); monitored.clear(); await refresh(true); }),
    submit: () => run(submit),
    refreshScore: () => refresh(true),
    submissionMenu: openAccount,
  };

  const watcher = vscode.workspace.createFileSystemWatcher('**/olinfo.xml');
  const timer = setInterval(() => { void refresh(); void refreshAccount(); }, 5000);
  context.subscriptions.push(item, indicator, upload, watcher, { dispose: () => { ++refreshId; clearInterval(timer); } },
    watcher.onDidCreate(() => void refresh(true)), watcher.onDidChange(() => void refresh(true)),
    watcher.onDidDelete(() => void refresh(true)), vscode.workspace.onDidGrantWorkspaceTrust(() => void refresh(true)),
    vscode.workspace.onDidChangeWorkspaceFolders(() => void refresh(true)),
    vscode.window.onDidChangeActiveTextEditor(() => {
      const root = rootFolder()?.uri.fsPath;
      if (root === activeRoot) return;
      activeRoot = root;
      void refresh(true);
    }),
    context.secrets.onDidChange(event => {
      if (event.key !== key) return;
      ++accountRequest;
      nextAccount = 0;
      cachedSession = undefined;
      account = undefined;
      onSessionChange();
      publish();
      if (accountVisible) void refreshAccount(true);
      void refresh(true);
    }),
    ...Object.entries(commands).map(([name, run]) => vscode.commands.registerCommand('olinfoTrainer.' + name, run)));
  activeRoot = rootFolder()?.uri.fsPath;
  void refresh(true);
  return {
    async catalog(options) { return catalog(api, await context.secrets.get(key), options); },
    setAccountVisible(visible) { accountVisible = visible; if (visible) void refreshAccount(true); },
    async open(kind, id) {
      if (kind === 'profile' && account?.username) {
        await vscode.env.openExternal(vscode.Uri.parse(origin + '/user/' + encodeURIComponent(account.username)));
        return;
      }
      const link = await project();
      if (!link) return;
      if (kind === 'history') await vscode.env.openExternal(vscode.Uri.parse(historyPath(link)));
      if (kind === 'problem') await vscode.env.openExternal(vscode.Uri.parse(origin + '/task/' + link.task));
      if (kind === 'row' && typeof id === 'string') {
        if (isTerry(link.task) && terryId.test(id)) {
          await run(async () => showTerryResult(link, id, await context.secrets.get(key)));
        } else if (!isTerry(link.task) && /^[1-9]\d*$/.test(id)) {
          await vscode.env.openExternal(vscode.Uri.parse(historyPath(link) + '/' + id));
        }
      }
    },
  };
}

module.exports = { registerSubmissions };
