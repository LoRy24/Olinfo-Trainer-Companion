const { searchPage, searchPath } = require('./training');
const { LoginRequired } = require('./submission-client');

// Each doubling of experience unlocks another half star, up to Training's five stars.
function levelFor({ points, solved }) {
  return Math.min(9, Math.floor(Math.log2(1 + solved / 3 + points / 100)));
}

function choose(tasks, level, previous) {
  const candidates = tasks.filter(task => task.score === undefined || task.score < task.maxScore);
  const others = candidates.filter(task => task.id !== previous);
  const pool = others.length ? others : candidates;
  // Prefer finishing a promising attempt. More experienced users can tackle larger gaps.
  const fraction = task => task.score / task.maxScore;
  const partial = pool.filter(task => task.score !== undefined).sort((a, b) => fraction(b) - fraction(a));
  if (partial.length && fraction(partial[0]) >= 0.8 - level * 0.05) return partial[0];
  const fresh = pool.filter(task => task.score === undefined);
  return fresh[Math.floor(Math.random() * fresh.length)] ?? partial[0];
}

async function catalog(api, session, { query, page, regional, suggest, previous }) {
  const read = async (path, number) => {
    let html;
    try {
      html = await api.page(path, session);
    } catch (error) {
      if (!session || !(error instanceof LoginRequired)) throw error;
      html = await api.page(path);
    }
    return searchPage(html, number, regional);
  };
  if (!suggest) return read(searchPath(query, page, regional), page);

  // The first page identifies the session and doubles as an introductory or fallback selection.
  const first = await read(regional ? '/tasks/terry/1' : '/tasks/1?unsolved=1&order=easiest', 1);
  const { username } = first;
  const level = username ? levelFor(await api.profile(username)) : 0;
  let tasks = first.tasks;
  let targeted = false;
  if (regional && username) {
    let current = first;
    for (let n = 2; current.hasNext && n <= 10; n++) {
      current = await read('/tasks/terry/' + n, n);
      if (current.username !== username) throw new LoginRequired();
      tasks.push(...current.tasks);
    }
  } else if (username && level > 0) {
    const result = await read('/tasks/1?unsolved=1&order=random&minDiff=' + level + '&maxDiff=' + (level + 1), 1);
    if (result.username !== username) throw new LoginRequired();
    if (result.tasks.some(task => task.score === undefined || task.score < task.maxScore)) {
      tasks = result.tasks;
      targeted = true;
    }
  }
  const task = choose(tasks, level, previous);
  const reason = !username ? 'Accedi per un suggerimento personalizzato.'
    : !task ? 'Nessun problema da completare in questo formato.'
      : task.score !== undefined ? 'Riparti dal tuo miglior punteggio.'
        : targeted ? 'Difficoltà consigliata · ' + (level + 1) / 2 + ' / 5 stelle'
          : 'Un problema che non hai ancora provato.';
  return { tasks: task ? [task] : [], username, hasNext: false, reason };
}

module.exports = { catalog, choose, levelFor };
