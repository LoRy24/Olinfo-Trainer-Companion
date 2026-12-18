const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { SubmissionClient } = require('../src/submission-client');
const { catalog, choose, levelFor } = require('../src/catalog');

const fixture = name => fs.readFileSync(path.join(__dirname, '../../shared/fixtures', name + '.html'), 'utf8');
const scores = fixture('catalog-scores');
const session = 'better-auth.session_token=fixture';
const options = { query: '', page: 1, regional: false };
const client = new SubmissionClient(async (url, request) => {
  const profile = url.pathname === '/user/Fixture.User';
  assert.equal(request.headers.Cookie, profile ? 'lang=it-IT' : 'lang=it-IT; ' + session);
  return new Response(profile ? fixture('profile') : scores);
});

test('catalogo autenticato distingue zero, punteggi parziali, risolti e mai provati', async () => {
  const { tasks, username } = await catalog(client, session, options);
  assert.equal(username, 'Fixture.User');
  assert.deepEqual(tasks.map(t => [t.title, t.score, t.color]), [
    ['Somma & differenza', 100, 'green'], ['Sequenza 2', 80, 'lime'],
    ['Prima prova', 0, 'red'], ['Mai provato', undefined, undefined],
  ]);
  assert.equal(choose(tasks, 3).id, 'partial');
  assert.equal(choose(tasks, 3, 'partial').id, 'fresh');
  assert.equal(choose(tasks.slice(0, 1), 0), undefined);
  const terry = await catalog(client, session, { ...options, regional: true });
  assert.equal(terry.tasks[1].maxScore, 50);
  assert.equal(terry.tasks[1].title, 'Frazioni');
  assert.equal(choose(terry.tasks, 3).score, 17);
  assert.equal(choose(terry.tasks.slice(0, 1), 3), undefined);
});

test('suggerimento usa punti e problemi risolti e limita la ricerca alla fascia scelta', async () => {
  assert.equal(levelFor({ points: 0, solved: 0 }), 0);
  assert.equal(levelFor({ points: 275, solved: 14 }), 3);
  assert.equal(levelFor({ points: 1000000, solved: 900 }), 9);
  const paths = [];
  const api = new SubmissionClient((url, request) => {
    paths.push(url.pathname + url.search);
    return client.request(url, request);
  });
  const result = await catalog(api, session, { ...options, suggest: true, previous: 'partial' });
  assert.equal(result.tasks[0].id, 'fresh');
  assert.deepEqual(paths, ['/tasks/1?unsolved=1&order=easiest', '/user/Fixture.User',
    '/tasks/1?unsolved=1&order=random&minDiff=3&maxDiff=4']);
});

test('Territoriali cerca anche nelle pagine successive ed esclude il punteggio pieno', async () => {
  const api = new SubmissionClient((url, request) => url.pathname === '/tasks/terry/2'
    ? new Response('<nav><a href="/user/Fixture.User">Profilo</a></nav><a href="/task/terry/new">Nuovo</a>')
    : client.request(url, request));
  const result = await catalog(api, session, { ...options, suggest: true, regional: true });
  assert.deepEqual(result.tasks, [{ id: 'terry/new', title: 'Nuovo' }]);
});

test('una sessione scaduta lascia disponibile il catalogo pubblico', async () => {
  const api = new SubmissionClient(async (_, req) => req.headers.Cookie.includes(session)
    ? new Response(null, { status: 401 }) : new Response(fixture('catalog')));
  const result = await catalog(api, session, { ...options, suggest: true });
  assert.equal(result.tasks.length, 1);
  assert.match(result.reason, /Accedi/);
});
