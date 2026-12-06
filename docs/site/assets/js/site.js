/* The page's behaviour: the twelve scenarios of the title scene (as marks in the picture and as rows of the ledger),
   the replay of the recorded gtaw run (assets/js/run-data.js), and stage mode. Every string a visitor reads comes from
   the page (the #i18n block), so this file is the same for every language. Works from file://, with no dependency. */
(function () {
  'use strict';

  var RUN = window.GTA_RUN || null;
  var TEXT = JSON.parse(document.getElementById('i18n').textContent);
  var reduced = !!(window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches);
  var SVG = 'http://www.w3.org/2000/svg';

  function $(id) {
    return document.getElementById(id);
  }
  function all(selector, root) {
    return [].slice.call((root || document).querySelectorAll(selector));
  }
  function t(key, values) {
    var text = TEXT[key] == null ? key : TEXT[key];
    for (var name in values || {}) text = text.split('{' + name + '}').join(values[name]);
    return text;
  }
  function el(tag, className, text) {
    var node = document.createElement(tag);
    if (className) node.className = className;
    if (text != null) node.textContent = text;
    return node;
  }
  function escapeHtml(text) {
    return String(text).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  }
  /** A pause that the story needs; with reduced motion nothing is paced. */
  function later(ms, fn) {
    return window.setTimeout(fn, reduced ? Math.min(ms, 40) : ms);
  }
  function shake(node) {
    node.classList.remove('shake');
    void node.offsetWidth;
    node.classList.add('shake');
  }
  /** One of the three shapes: the blob is the agents, the square is gtaw, the circle is the person. */
  function token(who) {
    var svg = document.createElementNS(SVG, 'svg');
    var use = document.createElementNS(SVG, 'use');
    var shape = { ai: 'blob', gtaw: 'square', you: 'circle' }[who];
    svg.setAttribute('class', 'tok tok-' + who);
    svg.setAttribute('aria-hidden', 'true');
    use.setAttribute('href', '#s-' + shape);
    svg.appendChild(use);
    return svg;
  }

  /* ---- what a scenario can be ------------------------------------------------------------------------------------ */

  var STATES = {
    blank: { text: '', who: '' },
    none: { text: 'stNone', who: '', look: 'st st-none' },
    writing: { text: 'stWriting', who: 'ai', look: 'st' },
    running: { text: 'stRunning', who: 'gtaw', look: 'st' },
    review: { text: 'stReview', who: 'ai', look: 'st' },
    failed: { text: 'stFailed', who: 'gtaw', look: 'st st-failed' },
    triage: { text: 'stTriage', who: 'ai', look: 'st' },
    waiting: { text: 'stWaiting', who: 'you', look: 'st st-waiting' },
    confirmed: { text: 'stConfirmed', who: 'you', look: 'st' },
    passed: { text: 'stPassed', who: '', look: 'stamp stamp-passed', locked: true },
    pinned: { text: 'stPinned', who: '', look: 'stamp stamp-pinned', locked: true }
  };

  /**
   * Turns the rows of a table into a ledger: scenario, kind, locked values, verdict, and who holds it. rows is the
   * model ([{scenario, kind, locked, state}]); paint(i) shows row i as its state says.
   */
  function ledger(table, rows) {
    var head = table.querySelector('thead tr');
    if (head) head.appendChild(el('th', '', t('colWho')));
    var lines = all('tbody tr', table).map(function (tr, i) {
      var row = rows[i];
      tr.textContent = '';
      var line = { tr: tr, shown: null };
      var id = el('td', 'c-scn');
      row.scenario.split(/([./])/).forEach(function (part) {
        id.appendChild(document.createTextNode(part));
        if (part === '.' || part === '/') id.appendChild(document.createElement('wbr'));
      });
      tr.appendChild(id);
      tr.appendChild(el('td', 'c-kind', row.kind));
      var lock = el('td', 'c-lock');
      line.lock = lock;
      line.chips = el('span', 'chips');
      row.locked.split(' ').forEach(function (value) {
        if (value) line.chips.appendChild(el('span', 'chip locked', value));
      });
      lock.appendChild(line.chips);
      tr.appendChild(lock);
      line.verdict = el('td', 'c-verdict');
      tr.appendChild(line.verdict);
      line.who = el('td', 'c-who');
      tr.appendChild(line.who);
      return line;
    });

    function paint(i, force) {
      var row = rows[i];
      var line = lines[i];
      var state = STATES[row.state];
      if (line.shown === row.state && !force) return;
      line.shown = row.state;
      line.tr.setAttribute('data-state', row.state);
      line.lock.classList.toggle('has', !!state.locked);
      if (state.locked) line.chips.removeAttribute('aria-hidden');
      else line.chips.setAttribute('aria-hidden', 'true'); // values not locked yet are not read out as locked
      all('.chip', line.chips).forEach(function (chip, n) {
        chip.style.transitionDelay = n * 90 + 'ms';
        chip.classList.toggle('on', !!state.locked);
      });
      line.verdict.textContent = '';
      if (state.text) line.verdict.appendChild(el('span', state.look, t(state.text)));
      line.who.textContent = '';
      line.who.classList.toggle('is-locked', !!state.locked);
      if (state.locked) { // the values are gtaw's now
        line.who.appendChild(token('gtaw'));
        line.who.appendChild(document.createTextNode(t('whoLocked')));
      }
      if (state.who) {
        line.who.appendChild(token(state.who));
        line.who.appendChild(document.createTextNode(t({ ai: 'whoAi', gtaw: 'whoGtaw', you: 'whoYou' }[state.who])));
      }
    }

    /** Shows a green nobody earned on every row that has no verdict yet; it does not take. */
    function claim() {
      rows.forEach(function (row, i) {
        if (row.state === 'passed' || row.state === 'pinned' || row.state === 'blank') return;
        var line = lines[i];
        line.verdict.textContent = '';
        line.verdict.appendChild(el('span', 'stamp stamp-claimed claim', t('stPassed')));
        line.shown = null;
      });
    }

    /**
     * Each column holds its widest state from the start (in ems of its cells, so it follows the type size): a column
     * that grew mid-replay would narrow the others, re-wrap their rows and move everything below.
     */
    function fit() {
      var line = lines[0];
      if (!line) return;
      function widest(cell, fill) {
        var most = 0;
        Object.keys(STATES).forEach(function (name) {
          var probe = el('span', '');
          probe.style.cssText = 'position:absolute;visibility:hidden;white-space:nowrap;left:0;top:0';
          fill(probe, STATES[name]);
          cell.appendChild(probe);
          most = Math.max(most, probe.offsetWidth);
          cell.removeChild(probe);
        });
        var look = getComputedStyle(cell); // cells are border-box: the width holds the gutters too
        var wide = most + parseFloat(look.paddingLeft) + parseFloat(look.paddingRight) + 2;
        return most ? wide / parseFloat(look.fontSize) + 'em' : null; // not laid out: keep the CSS
      }
      function hold(name, width) {
        if (width) table.style.setProperty(name, width);
      }
      hold('--verdict', widest(line.verdict, function (probe, state) {
        if (state.text) probe.appendChild(el('span', state.look, t(state.text)));
      }));
      hold('--who', widest(line.who, function (probe, state) {
        if (state.locked) {
          probe.appendChild(token('gtaw'));
          probe.appendChild(document.createTextNode(t('whoLocked')));
        }
        if (state.who) {
          probe.appendChild(token(state.who));
          probe.appendChild(document.createTextNode(t({ ai: 'whoAi', gtaw: 'whoGtaw', you: 'whoYou' }[state.who])));
        }
      }));
      // on a phone each row is a small grid: the verdict line keeps the height of its tallest state
      if (window.getComputedStyle(line.tr).display !== 'grid') return table.style.removeProperty('--verdict-h');
      var tall = 0;
      Object.keys(STATES).forEach(function (name) {
        if (!STATES[name].text) return;
        var probe = el('div', '');
        probe.style.cssText = 'position:absolute;visibility:hidden;left:0;top:0;width:' + line.verdict.clientWidth + 'px';
        probe.appendChild(el('span', STATES[name].look, t(STATES[name].text)));
        line.verdict.appendChild(probe);
        tall = Math.max(tall, probe.offsetHeight);
        line.verdict.removeChild(probe);
      });
      if (tall) table.style.setProperty('--verdict-h', tall + 'px');
    }

    rows.forEach(function (row, i) { paint(i); });
    fit();
    if (document.fonts && document.fonts.ready) document.fonts.ready.then(fit);
    window.addEventListener('resize', fit); // the gutters change with the width
    return { paint: paint, claim: claim };
  }

  /* ---- the title scene: twelve scenarios, as marks and as rows --------------------------------------------------- */

  var board = null;

  function setUpBoard() {
    var table = $('ledger-table');
    var canvas = $('art');
    var rows = all('tbody tr', table).map(function (tr) {
      var cells = tr.children;
      return {
        scenario: cells[0].textContent,
        kind: cells[1].textContent,
        locked: cells[2].textContent,
        end: tr.getAttribute('data-end'),
        state: 'blank'
      };
    });
    var paper = ledger(table, rows);
    var style = window.getComputedStyle(document.documentElement);
    function ink(name) {
      return style.getPropertyValue('--' + name).trim();
    }
    var art = window.GtaArt.create(canvas, rows.length, {
      reduced: reduced,
      colors: {
        paper: ink('paper'), ink: ink('ink'), pink: ink('pink'), blue: ink('blue'), yellow: ink('yellow'),
        green: ink('green'), red: ink('red'), violet: ink('violet')
      }
    });
    var order = [0, 4, 1, 7, 2, 9, 5, 11, 3, 8, 6, 10]; // the scenarios do not start top to bottom
    var timers = [];
    var tried = 0;

    function move(index, state) {
      rows[index].state = state;
      paper.paint(index);
      art.set(index, state);
      desk();
    }
    function at(ms, fn) {
      timers.push(later(ms, fn));
    }

    var said = '';
    var live = el('p', 'sr'); // what a screen reader hears: once the scenarios have settled, not each step on the way
    live.setAttribute('role', 'status');
    document.body.appendChild(live);
    var liveTimer = 0;
    function desk() {
      var waiting = rows.filter(function (row) { return row.state === 'waiting'; }).length;
      var open = rows.filter(function (row) { return row.state !== 'passed' && row.state !== 'pinned'; }).length;
      var passed = rows.filter(function (row) { return row.state === 'passed'; }).length;
      var text = waiting > 0 ? (waiting === 1 ? t('okOne') : t('okMany', { n: waiting }))
        : open === 0 ? t('okDone', { p: passed, d: rows.length - passed }) : t('okNone');
      all('[data-key="ok"]').forEach(function (key) {
        var focused = document.activeElement === key;
        key.disabled = waiting === 0;
        if (focused && key.disabled) { // keep the keyboard user's place
          var force = key.closest('.desk').querySelector('[data-key="force"]');
          if (force) force.focus({ preventScroll: true });
        }
      });
      // a screen reader hears where things settle: OK pins one row after another, the run moves for seconds
      window.clearTimeout(liveTimer);
      liveTimer = window.setTimeout(function () {
        var moving = rows.some(function (row) { return row.state !== 'passed' && row.state !== 'pinned' && row.state !== 'waiting'; });
        if (!moving && live.textContent !== text) live.textContent = text;
      }, 400);
      if (text === said) return;
      said = text;
      all('[data-note="ok"]').forEach(function (note) {
        note.textContent = text;
        if (open !== 0) return;
        var again = el('button', 'tool', t('again'));
        again.type = 'button';
        again.addEventListener('click', function () {
          var key = note.parentNode.parentNode.querySelector('[data-key="force"]');
          run();
          if (key) key.focus();
        });
        note.appendChild(document.createTextNode(' '));
        note.appendChild(again);
      });
    }

    /** The illustrative part: each scenario goes through the steps a scenario goes through, and stops where it must. */
    function run() {
      timers.forEach(window.clearTimeout);
      timers = [];
      rows.forEach(function (row, i) { row.answered = false; move(i, 'blank'); });
      rows.forEach(function (row, i) {
        at(700 + i * 70, function () { move(i, 'none'); });
      });
      var base = 700 + rows.length * 70 + 900;
      rows.forEach(function (row, i) {
        var start = base + order[i % order.length] * 520;
        at(start, function () { move(i, 'writing'); });
        at(start + 1500, function () { move(i, 'running'); });
        if (row.end === 'passed') {
          at(start + 2800, function () { move(i, 'review'); });
          at(start + 3900, function () { move(i, 'passed'); });
        } else {
          at(start + 2800, function () { move(i, 'failed'); });
          at(start + 3600, function () { move(i, 'triage'); });
          at(start + 4600, function () { move(i, 'waiting'); });
        }
      });
    }

    function ok() {
      var n = 0;
      rows.forEach(function (row, i) {
        if (row.state !== 'waiting') return;
        row.answered = true; // the visitor's OK: kept even if a print cuts its stamps short
        timers.push(window.setTimeout(function () { move(i, 'pinned'); }, reduced ? 0 : n * 150));
        n++;
      });
      return n > 0;
    }

    /** The visitor tries to make everything green. The claim shows for a moment, then what gtaw can prove. */
    function force(event) {
      tried++;
      all('[data-tried]').forEach(function (node) { node.textContent = tried; });
      all('[data-force-text]').forEach(function (node) {
        node.textContent = t(tried === 1 ? 'forceRefused' : tried === 2 ? 'forceRefused2' : 'forceRefused3');
      });
      all('[data-note="force"]').forEach(function (node) { node.classList.add('refused'); });
      paper.claim();
      art.claim();
      var key = event && event.currentTarget;
      window.setTimeout(function () {
        rows.forEach(function (row, i) { paper.paint(i, true); });
        if (key) shake(key);
      }, 1000);
    }

    all('[data-key="ok"]').forEach(function (key) { key.addEventListener('click', ok); });
    all('[data-key="force"]').forEach(function (key) { key.addEventListener('click', force); });

    /**
     * In stage mode a desk keeps the height of its longest message: a note that grows from one line to three as the
     * scenarios start waiting would push every scene below it down while the presenter is on one of them.
     */
    function reserve() {
      all('[data-note="ok"]').forEach(function (note) {
        var desk = note.closest('.desk');
        desk.style.minHeight = '';
        if (!document.body.classList.contains('stage')) return;
        var kept = [].slice.call(note.childNodes);
        var tallest = 0;
        [t('okNone'), t('okOne'), t('okMany', { n: rows.length }), t('okDone', { p: rows.length, d: rows.length })]
          .forEach(function (text, n, list) {
            note.textContent = text;
            if (n === list.length - 1) { // as desk() shows it: with the Run-again button
              note.appendChild(document.createTextNode(' '));
              note.appendChild(el('button', 'tool', t('again')));
            }
            tallest = Math.max(tallest, desk.offsetHeight);
          });
        note.textContent = '';
        kept.forEach(function (node) { note.appendChild(node); });
        desk.style.minHeight = tallest + 'px';
      });
    }

    var stage = $('art-stage');
    var fit = 0;
    window.addEventListener('resize', function () {
      window.clearTimeout(fit);
      fit = window.setTimeout(function () { art.resize(); reserve(); }, 120);
    });
    if ('IntersectionObserver' in window) {
      new IntersectionObserver(function (entries) {
        art.visible = entries[0].isIntersecting;
        if (art.visible) art.start();
      }).observe(stage);
    }
    document.addEventListener('visibilitychange', function () {
      if (!document.hidden) art.start();
    });
    $('title').addEventListener('pointermove', function (event) {
      var box = stage.getBoundingClientRect();
      art.point(((event.clientX - box.left) / box.width - 0.5) * 2, ((event.clientY - box.top) / box.height - 0.5) * 2);
    });

    /** Brings every scenario still on its way to where it stops, in about a second and a half. */
    function hurry() {
      timers.forEach(window.clearTimeout);
      timers = [];
      var n = 0;
      order.forEach(function (i) {
        var row = rows[i];
        if (row.state === 'passed' || row.state === 'pinned' || row.state === 'waiting') return;
        at(n++ * 120, function () { move(i, row.end === 'passed' ? 'passed' : 'waiting'); });
      });
    }

    board = {
      ok: ok,
      hurry: hurry,
      run: run,
      running: function () { return rows.some(function (row) { return row.state !== 'passed' && row.state !== 'pinned' && row.state !== 'waiting'; }); },
      done: function () { return rows.every(function (row) { return row.state === 'passed' || row.state === 'pinned'; }); },
      force: function (scene) {
        var key = scene.querySelector('[data-key="force"]');
        if (key) key.click();
      },
      waiting: function () { return rows.some(function (row) { return row.state === 'waiting'; }); },
      stage: function (on) { art.setMarkScale(on ? 1.15 : 1); }
    };
    // paper shows where the run stops, as the page without script does: every scenario with gtaw's final verdict
    // and the screen gets back the run as it was: the answer stays the visitor's to give
    var before = null;
    function settle() {
      if (before) return;
      before = rows.map(function (row) { return row.state; });
      timers.forEach(window.clearTimeout);
      timers = [];
      rows.forEach(function (row, i) {
        var end = row.end === 'passed' ? 'passed' : 'pinned';
        if (row.state !== end) move(i, end);
      });
    }
    function unsettle() {
      if (!before) return;
      var kept = before;
      before = null;
      rows.forEach(function (row, i) {
        var was = kept[i] === 'waiting' && row.answered ? 'pinned' : kept[i]; // an OK already given stays given
        if (row.state !== was) move(i, was);
      });
      hurry(); // a scenario stopped on its way goes on to where it stops
    }
    window.addEventListener('beforeprint', settle);
    window.addEventListener('afterprint', unsettle);
    var printing = window.matchMedia && window.matchMedia('print');
    if (printing && printing.addEventListener) printing.addEventListener('change', function (event) { (event.matches ? settle : unsettle)(); });
    run();
  }

  /* ---- the replay of the recorded run --------------------------------------------------------------------------- */

  var replay = null;

  function setUpReplay() {
    if (!RUN) return;
    var log = $('log');
    var form = $('reply-form');
    var input = $('reply');
    var key = $('reply-key');
    var hint = $('reply-hint');
    var pen = $('pen');
    var tickets = $('tickets');
    var rows = [
      { scenario: 's01', id: 'borrow.book/s01', kind: '', locked: '', state: 'blank' },
      { scenario: 's02', id: 'borrow.book/s02', kind: '', locked: '', state: 'blank' }
    ];
    var beats = [];
    var next = 0;
    var playing = false;
    var queuedAt = 0; // when a reply held back by the refusal beat went
    var resetAt = 0; // when Replay last reset the run
    var timers = [];
    var lock = {};
    var scenarios = {};
    var refused = false; // the presentation has tried to change a locked value in this run
    var printed = 0; // when gtaw's refusal of it printed

    RUN.events.forEach(function (event) {
      if (event.actor === 'you') beats.push({ reply: event.did, events: [] });
      else if (beats.length) beats[beats.length - 1].events.push(event);
    });
    try {
      var shard = JSON.parse(RUN.files['shard.json']);
      for (var item in shard) lock[item.split('#')[0]] = shard[item].tokens;
    } catch (e) {
      lock = {};
    }
    // the scenarios of the approved spec: title, WHEN and THEN
    (RUN.files['spec.md'] || '').replace(
      /#### Scenario: (.*)\n<!-- gta: id=(\S+) [^>]*-->\n- \*\*WHEN\*\* (.*)\n- \*\*THEN\*\* (.*)/g,
      function (match, title, id, when, then) {
        scenarios[id] = { title: title, when: when.replace(/`/g, ''), then: then };
      }
    );
    rows.forEach(function (row) { row.locked = (lock[row.id] || []).join(' '); });
    var paper = ledger($('loop-table'), rows);
    function move(index, state) {
      rows[index].state = state;
      paper.paint(index);
    }

    // what the ledger and the tickets do when an event of the recording is shown
    var effects = {
      'spec-r1': function () { move(0, 'none'); move(1, 'none'); },
      question: function () { move(1, 'waiting'); },
      answered: function () { move(1, 'none'); },
      approval: function () { move(0, 'waiting'); move(1, 'waiting'); },
      approved: function () { move(0, 'none'); move(1, 'none'); },
      'author-s01': function () { move(0, 'writing'); },
      's01-submitted': function () { move(0, 'running'); },
      'review-s01': function () { move(0, 'review'); },
      's01-passed': function () { move(0, 'passed'); printTicket(rows[0], 'passed'); },
      'author-s02': function () { move(1, 'writing'); },
      's02-failed': function () {
        if (reduced) return move(1, 'failed'); // every line of a beat lands at once: keep the order
        move(1, 'running');
        timers.push(later(450, function () { move(1, 'failed'); }));
      },
      triage: function () { move(1, 'triage'); },
      defect: function () { move(1, 'waiting'); },
      'defect-confirmed': function () { move(1, 'confirmed'); },
      'author-pin': function () { move(1, 'writing'); },
      pinned: function () { move(1, 'pinned'); printTicket(rows[1], 'pinned'); }
    };

    function setPen(who) {
      pen.setAttribute('data-who', who);
      pen.textContent = '';
      if (who !== 'done') pen.appendChild(token(who));
      pen.appendChild(document.createTextNode(t({ you: 'penYou', ai: 'penAi', gtaw: 'penGtaw', done: 'penDone' }[who])));
    }

    function add(className, who, what) {
      var entry = el('div', 'entry ' + className);
      var pre = null;
      if (className.indexOf('block') >= 0) {
        pre = el('pre');
        // each line hangs from its marker ("1.", "A)", "-", "✓"): a wrapped line lines up under its text, not column 0.
        // The text keeps its spaces and line ends, so a copied block reads as gtaw printed it.
        var source = what.split('\n');
        pre.innerHTML = source.map(function (line, n) {
          var lead = line.match(/^(\s*)((?:\d+\.|[A-Z]\)|-|✓|·)\s+)?/);
          var rest = line.slice(lead[1].length);
          var text = escapeHtml(lead[1]) + escapeHtml(rest)
            .replace(/^(──.*)$/, '<span class="hd">$1</span>')
            .replace(/(←.*)$/, '<span class="rec">$1</span>');
          var end = n < source.length - 1 ? '\n' : '';
          return '<span class="ln" style="--in:' + (lead[1].length + (lead[2] || '').length) + '">' + text + end + '</span>';
        }).join('');
        entry.appendChild(pre);
      } else {
        entry.appendChild(el('span', 'entry-who', who));
        entry.appendChild(el('span', 'entry-what', what));
      }
      log.appendChild(entry);
      aim();
      // it rises into place: aim again once it stands still
      if (pre && !reduced) entry.addEventListener('animationend', aim, { once: true });
    }

    /**
     * The log shows its end, or, when its last entry is a block taller than the log, that block's question: its last
     * "── … ──" header, just below the fade at the top of the log.
     */
    function aim() {
      log.scrollTop = log.scrollHeight;
      var entry = log.lastElementChild;
      var pre = entry && entry.querySelector('pre');
      if (pre && entry.offsetHeight > log.clientHeight) {
        var heads = pre.querySelectorAll('.hd');
        var mark = heads.length > 1 ? heads[heads.length - 1] : entry;
        log.scrollTop += mark.getBoundingClientRect().top - log.getBoundingClientRect().top - 26;
      }
    }

    function command(args) {
      var shown = [];
      for (var i = 0; i < args.length; i++) {
        if (args[i] === '--token') {
          i++; // the brief's one-time token says nothing to a reader
          continue;
        }
        shown.push(/\s/.test(args[i]) ? '"' + args[i] + '"' : args[i]);
      }
      return './gtaw ' + shown.join(' ');
    }

    /** The lines one event of the recording becomes: [className, who, what, pause before the next]. */
    function lines(event) {
      if (event.actor) {
        var who = { analyst: 'actorAnalyst', 'test-author': 'actorAuthor', reviewer: 'actorReviewer' }[event.actor];
        var did = {
          'write-spec': t('didWriteSpec', { file: event.did }),
          'apply-answer': t('didApplyAnswer'),
          'write-seed': t('didWriteSeed'),
          'write-test': t('didWriteTest', { file: event.did }),
          pin: t('didPin', { text: event.did })
        }[event.k];
        return [['agent', t(who), did || event.did, 620]];
      }
      var out = event.out || {};
      var result = [['call', '$', command(event.gtaw), 260]];
      if (out.display) {
        result.push(['block' + (event.k === 'done' ? ' end' : ''), '', out.display, 500]);
      } else if (out.result) {
        var tone = /^passed/.test(out.result) ? ' ok' : /FAILED|^defect-found/.test(out.result) ? ' bad' : '';
        result.push(['gtaw' + tone, t('actorGtaw'), out.result, 520]);
      } else if (out.agent) {
        result.push(['gtaw', t('actorGtaw'), t('dispatch', { agent: out.agent }) + ' · ' + out.brief, 420]);
      } else if (out.items) {
        var items = out.items.map(function (entry) { return entry.id + ' ' + entry.status; }).join(' · ');
        result.push(['gtaw', t('actorGtaw'), t('statusLine', { items: items }), 300]);
      }
      return result;
    }

    function ready() {
      playing = false;
      hint.textContent = '';
      if (next >= beats.length) {
        setPen('done');
        input.disabled = true;
        input.value = '';
        input.placeholder = '';
        hint.textContent = t('replyDone');
        log.scrollTop = log.scrollHeight; // the hint took room from the log: its last line stays in view
        key.disabled = false;
        key.firstChild.nodeValue = t('replayAgain') + ' ';
        showEvidence();
        window.dispatchEvent(new Event('scroll')); // the scene grew: the header and the foot fade look again
        var box = key.getBoundingClientRect(); // the reader was replying with the key and still sees it: Enter runs it again
        var inView = box.top >= 56 && box.bottom <= window.innerHeight; // in full view, not under the header
        if (keyed && !document.body.classList.contains('stage') && document.activeElement === document.body && inView) key.focus({ preventScroll: true });
        else if (document.activeElement === key && !inView) key.blur(); // a hidden Replay must not take the next Enter
        return;
      }
      setPen('you');
      input.disabled = false;
      input.value = '';
      input.placeholder = beats[next].reply;
      key.disabled = false;
      key.firstChild.nodeValue = beats[next].reply + ' ';
      if (document.body.classList.contains('stage')) return;
      var box = input.getBoundingClientRect();
      var seen = box.bottom > 0 && box.top < window.innerHeight;
      var free = document.activeElement === document.body || $('console').contains(document.activeElement);
      if (seen && free) (typing ? input : key).focus({ preventScroll: true });
    }

    var typing = false; // the reply was typed in the input, so the next one probably will be too
    function play(beat) {
      typing = document.activeElement === input;
      if (!typing && document.activeElement === key) key.blur(); // ready() gives it back
      playing = true;
      input.disabled = true;
      key.disabled = true;
      hint.textContent = '';
      add('you', t('actorYou'), beat.reply);
      var delay = 420;
      beat.events.forEach(function (event) {
        var first = true;
        lines(event).forEach(function (line) {
          var withEffect = first;
          first = false;
          timers.push(later(delay, function () {
            setPen(event.actor ? 'ai' : 'gtaw');
            add(line[0], line[1], line[2]);
            if (withEffect && effects[event.k]) effects[event.k]();
          }));
          delay += line[3];
        });
      });
      timers.push(later(delay, ready));
    }

    var PLAIN_OK = /^\s*(?:ok|okay|\u597d\u7684|\u597d|\u786e\u8ba4|\u78ba\u8a8d|\u540c\u610f)[\s,\uff0c;\uff1b\u3002.!\uff01]*$/i;
    function reply(text) {
      if (playing) return false;
      if (next >= beats.length) {
        if (Date.now() - queuedAt < 800) return false; // a click meant for the held reply does not wipe the run it ended
        reset();
        resetAt = Date.now();
        return true;
      }
      if (Date.now() - resetAt < 400) return false; // the second click of a double click on Replay does not reply
      var expected = beats[next].reply;
      // gtaw takes a flow's id where it took its number: so does the replay
      var same = /^\d+$/.test(expected) && text === (RUN.meta && RUN.meta.flow);
      // and every reply it reads as a plain OK (AnswerParser.PLAIN_OK): okay and the Chinese aliases, with trailing punctuation
      if (/^ok$/i.test(expected) && PLAIN_OK.test(text)) same = true;
      if (text && !same && text.toLowerCase() !== expected.toLowerCase()) {
        hint.textContent = t('replyHintWrong', { reply: expected });
        shake(form);
        return false;
      }
      play(beats[next++]);
      return true;
    }

    function reset() {
      timers.forEach(window.clearTimeout);
      timers = [];
      next = 0;
      refused = false;
      printed = 0;
      log.textContent = '';
      all('.ticket', tickets).forEach(function (ticket) { tickets.removeChild(ticket); });
      $('ticket-slot').hidden = false;
      $('evidence').hidden = true;
      rows.forEach(function (row, i) { move(i, 'blank'); });
      ready();
      window.dispatchEvent(new Event('scroll')); // the scene shrank: the page's place is taken anew
    }

    /** A ticket: the scenario with its locked values punched in. They can be typed over; they do not stay changed. */
    function printTicket(row, verdict) {
      var scenario = scenarios[row.id] || { when: '' };
      var tokens = lock[row.id] || [];
      $('ticket-slot').hidden = true;
      var ticket = el('div', 'ticket');
      var head = el('div', 'ticket-head');
      head.appendChild(el('span', '', row.id));
      head.appendChild(el('span', 'stamp stamp-' + verdict, t(verdict === 'passed' ? 'stPassed' : 'stPinned')));
      ticket.appendChild(head);
      ticket.appendChild(el('p', 'ticket-label', t('ticketWhen')));
      ticket.appendChild(el('p', 'ticket-when', scenario.when));
      ticket.appendChild(el('p', 'ticket-label', t('ticketThen')));
      var values = el('div', 'ticket-values');
      var note = el('p', 'ticket-try', t('ticketEdit'));
      note.setAttribute('role', 'status');
      tokens.forEach(function (value) {
        var punch = el('input', 'punch');
        punch.value = value;
        punch.size = Math.max(3, value.length);
        punch.spellcheck = false;
        punch.setAttribute('aria-label', t('ticketThen') + ' ' + value);
        var timer = 0;
        function restore() {
          window.clearTimeout(timer);
          if (punch.value === value) return;
          punch.value = value;
          punch.classList.remove('back');
          void punch.offsetWidth;
          punch.classList.add('back');
          note.className = 'ticket-refused';
          note.textContent = t('ticketRefused', { tokens: value });
          note.appendChild(el('span', '', t('ticketRefusedNote')));
        }
        punch.addEventListener('input', function () {
          window.clearTimeout(timer);
          timer = window.setTimeout(restore, 800);
        });
        punch.addEventListener('blur', restore);
        punch.addEventListener('keydown', function (event) {
          if (event.key === 'Enter') restore();
        });
        values.appendChild(punch);
      });
      ticket.appendChild(values);
      if (verdict === 'pinned') {
        var pin = RUN.events.filter(function (event) { return event.k === 'pin'; })[0];
        if (pin) ticket.appendChild(el('p', 'ticket-pin', pin.did));
      }
      ticket.appendChild(note);
      tickets.appendChild(ticket);
    }

    /* what the run left behind */
    function diff(before, after) {
      var a = before.split('\n');
      var b = after.split('\n');
      var table = [];
      var i, j;
      for (i = a.length; i >= 0; i--) {
        table[i] = [];
        for (j = b.length; j >= 0; j--) {
          table[i][j] = i === a.length || j === b.length ? 0 : a[i] === b[j] ? table[i + 1][j + 1] + 1 : Math.max(table[i + 1][j], table[i][j + 1]);
        }
      }
      var out = [];
      i = 0;
      j = 0;
      while (i < a.length || j < b.length) {
        if (i < a.length && j < b.length && a[i] === b[j]) {
          out.push(['ctx', a[i]]);
          i++;
          j++;
        } else if (i < a.length && (j === b.length || table[i + 1][j] >= table[i][j + 1])) {
          out.push(['del', a[i++]]);
        } else {
          out.push(['add', b[j++]]);
        }
      }
      var keep = out.map(function () { return false; });
      out.forEach(function (line, n) {
        if (line[0] === 'ctx') return;
        for (var k = Math.max(0, n - 1); k <= Math.min(out.length - 1, n + 1); k++) keep[k] = true;
      });
      var html = '';
      var gap = false;
      out.forEach(function (line, n) {
        if (!keep[n]) {
          gap = true;
          return;
        }
        if (gap && html) html += '<span class="gap">  ⋯</span>';
        gap = false;
        var mark = line[0] === 'add' ? '+ ' : line[0] === 'del' ? '- ' : '  ';
        html += '<span class="' + line[0] + '">' + mark + escapeHtml(line[1] || ' ') + '</span>';
      });
      return html;
    }

    var tabs = [
      ['tabSpec', function () { return diff(RUN.files['spec-r1.md'], RUN.files['spec.md']); }],
      ['tabTest', function () {
        return RUN.files['test.java'].split('\n').map(function (line) {
          return '<span class="' + (line.indexOf('@KnownDefect(') >= 0 ? 'hit' : 'ctx') + '">' + escapeHtml(line || ' ') + '</span>';
        }).join('');
      }],
      ['tabLock', function () { return escapeHtml(RUN.files['shard.json']).replace(/("tokens" : )(\[[^\]]*\])/g, '$1<b>$2</b>'); }],
      ['tabCommits', function () { return escapeHtml(RUN.files['commits.txt']).replace(/^([0-9a-f]{7})/gm, '<b>$1</b>'); }],
      ['tabReport', function () { return escapeHtml(RUN.files['report.md']); }]
    ];
    function showTab(index) {
      var body = $('tab-body');
      body.textContent = '';
      body.appendChild(el('p', 'tab-note', t(tabs[index][0] + 'Note')));
      var pre = el('pre');
      pre.innerHTML = tabs[index][1]();
      pre.tabIndex = 0; // it scrolls: the keyboard can scroll it
      pre.setAttribute('aria-label', t(tabs[index][0]));
      body.appendChild(pre);
      body.setAttribute('aria-labelledby', 'tab-' + index);
      all('.tab', $('tabs')).forEach(function (button, n) {
        button.setAttribute('aria-selected', n === index ? 'true' : 'false');
        button.tabIndex = n === index ? 0 : -1;
      });
      var hit = pre.querySelector('.hit');
      if (hit) pre.scrollTop = hit.offsetTop - pre.offsetTop - 120;
      function more() {
        pre.classList.toggle('more', pre.scrollTop + pre.clientHeight < pre.scrollHeight - 2);
        pre.classList.toggle('wide', pre.scrollLeft + pre.clientWidth < pre.scrollWidth - 2);
      }
      more();
      pre.addEventListener('scroll', more, { passive: true });
      if (window.ResizeObserver) new ResizeObserver(more).observe(pre); // stage mode and the window change what is below
    }
    tabs.forEach(function (tab, index) {
      var button = el('button', 'tab', t(tab[0]));
      button.type = 'button';
      button.id = 'tab-' + index;
      button.setAttribute('role', 'tab');
      button.setAttribute('aria-controls', 'tab-body');
      button.addEventListener('click', function () { showTab(index); });
      button.addEventListener('keydown', function (event) {
        var step = { ArrowRight: 1, ArrowLeft: -1 }[event.key];
        if (event.key === 'Home') step = -index;
        if (event.key === 'End') step = tabs.length - 1 - index;
        if (step === undefined) return;
        if (document.body.classList.contains('stage') && (event.key === 'ArrowLeft' || event.key === 'ArrowRight')) return; // they present
        event.preventDefault();
        event.stopPropagation();
        var to = (index + step + tabs.length) % tabs.length;
        showTab(to);
        $('tab-' + to).focus();
      });
      $('tabs').appendChild(button);
    });
    function showEvidence() {
      $('evidence').hidden = false;
      showTab(0);
    }

    var queued = 0; // a reply sent while the refusal is being read
    var keyed = false; // the last reply came from the reply key or the field
    // a held-down Enter sends one reply, or runs a finished replay again once: each reply takes a fresh press
    form.addEventListener('keydown', function (event) {
      if (event.repeat && event.key === 'Enter') event.preventDefault(); // a held Enter does not play the recording on
    });
    form.addEventListener('submit', function (event) {
      event.preventDefault();
      keyed = document.activeElement === key || document.activeElement === input;
      if (queued) queuedAt = Date.now(); // a reply that replaces a held one counts as it: the next click does not reset
      window.clearTimeout(queued); // one reply, whichever way it comes
      queued = 0;
      if (replay && replay.refusing()) { // the refusal beat holds for a click or Enter too: the reply goes once it has been read
        queued = window.setTimeout(function () {
          if (document.body.classList.contains('stage')) $('console').scrollIntoView({ block: 'nearest', behavior: reduced ? 'auto' : 'smooth' }); // where it plays
          queuedAt = Date.now();
          queued = 0;
          form.dispatchEvent(new Event('submit', { cancelable: true }));
        }, 150);
        return;
      }
      reply(input.value.trim());
    });
    $('run-meta').textContent = t('runMeta', RUN.meta);
    /** Types over the first locked value of the first ticket, the way a model would, and lets gtaw refuse it. */
    function refuse() {
      var punch = tickets.querySelector('.punch');
      refused = Date.now();
      if (!punch) return false;
      var value = punch.value;
      punch.value = value.slice(0, -1) + (value.slice(-1) === '0' ? '1' : '0');
      punch.dispatchEvent(new Event('input'));
      later(800, function () { // gtaw puts it back (at once with reduced motion)
        punch.dispatchEvent(new Event('blur'));
        printed = Date.now();
      });
      return true;
    }
    log.setAttribute('data-empty', t('logEmpty'));
    replay = {
      aim: aim,
      canRefuse: function () { return !refused && !!tickets.querySelector('.punch'); },
      refusing: function () { // a second to be read, longer until it prints (never past two seconds, whatever the field did)
        if (!refused) return false;
        if (!printed) return Date.now() - refused < 2000;
        return Date.now() - printed < (reduced ? 400 : 1000); // read from when it prints
      },
      refuse: refuse,
      firstTicket: function () { return tickets.querySelector('.ticket'); },
      canReply: function () { return !playing && next < beats.length; },
      playing: function () { return playing; },
      reply: function () { return reply(''); }
    };
    ready();
  }

  /* ---- the rest of the page ------------------------------------------------------------------------------------- */

  var PUNCT = /^([^\u3001\u3002\uff0c\uff1a\uff1b\uff01\uff1f]+)([\u3001\u3002\uff0c\uff1a\uff1b\uff01\uff1f]+)$/;
  /** Without the rising words: a Chinese character and the punctuation after it stay together, the mark not underlined. */
  function punctuation(heading) {
    all('em', heading).forEach(function (em) {
      [].slice.call(em.childNodes).forEach(function (child) {
        if (child.nodeType !== 3) return;
        var fragment = document.createDocumentFragment();
        child.nodeValue.split(/([^\s\u3001\u3002\uff0c\uff1a\uff1b\uff01\uff1f][\u3001\u3002\uff0c\uff1a\uff1b\uff01\uff1f]+)/).forEach(function (part) {
          var tail = part.match(PUNCT);
          if (!tail) {
            if (part) fragment.appendChild(document.createTextNode(part));
            return;
          }
          var pair = el('span', 'nb', tail[1]);
          pair.appendChild(el('span', 'pn', tail[2]));
          fragment.appendChild(pair);
        });
        em.replaceChild(fragment, child);
      });
    });
  }

  /** Wraps the words of a heading (the characters, where a language has no spaces) so that they can rise in turn. */
  function kinetic(heading) {
    var perCharacter = /^zh/.test(document.documentElement.lang);
    var count = 0;
    function wrap(text) {
      // a character keeps the punctuation that follows it, so that a line never starts with a full stop
      var parts = perCharacter ? text.match(/\s+|[^\s][\u3001\u3002\uff0c\uff1a\uff1b\uff01\uff1f.,:;!?]*/g) || [] : text.split(/(\s+)/);
      var fragment = document.createDocumentFragment();
      parts.forEach(function (part) {
        if (!part) return;
        if (/^\s+$/.test(part)) {
          fragment.appendChild(document.createTextNode(' '));
          return;
        }
        var outer = el('span', 'kw');
        var inner = el('span', '', part);
        var tail = perCharacter && part.match(PUNCT);
        inner.style.setProperty('--i', count);
        outer.appendChild(inner);
        if (tail) { // the mark rises with its character, in a box of its own: a key word's underline stops before it
          inner.textContent = tail[1];
          var mark = el('span', 'pn', tail[2]);
          mark.style.setProperty('--i', count);
          outer.appendChild(mark);
        }
        count++;
        fragment.appendChild(outer);
      });
      return fragment;
    }
    function walk(node) {
      [].slice.call(node.childNodes).forEach(function (child) {
        if (child.nodeType === 3) node.replaceChild(wrap(child.nodeValue), child);
        else if (child.nodeType === 1 && child.tagName !== 'CODE') walk(child);
      });
    }
    heading.setAttribute('aria-label', heading.textContent);
    walk(heading);
    heading.classList.add('kin');
  }

  function setUpPage() {
    var scenes = all('[data-scene]');
    var links = all('.nav a');

    if ('IntersectionObserver' in window && !reduced) {
      all('[data-kinetic]').forEach(kinetic);
      var reveal = new IntersectionObserver(function (entries) {
        entries.forEach(function (entry) {
          if (!entry.isIntersecting) return;
          entry.target.classList.add('in');
          reveal.unobserve(entry.target);
        });
      }, { threshold: 0, rootMargin: '0px 0px -40px 0px' }); // a block shows once it clears the foot fade; a block taller than the screen as soon as it comes in
      all('.reveal, .kin').forEach(function (node) { reveal.observe(node); });
    } else {
      all('.reveal').forEach(function (node) { node.classList.add('in'); });
      if (/^zh/.test(document.documentElement.lang)) all('[data-kinetic]').forEach(punctuation);
    }

    function currentScene() {
      var middle = window.innerHeight / 2;
      var found = scenes[0];
      scenes.forEach(function (scene) {
        if (scene.getBoundingClientRect().top <= middle) found = scene;
      });
      return found;
    }
    var top = $('top');
    var nights = all('.night');
    var ticking = false;
    var shown = null; // the scene the reader stopped on
    var into = 0; // and how far into it
    var padded = []; // scenes given room below for their last stop
    var HEAD = 56; // the header's height
    var resizing = false;
    var printing = null; // while paper is laid out: where the screen was, to come back to
    var paper = window.matchMedia && window.matchMedia('print');
    var screenY = window.scrollY; // the last scroll position the screen itself had
    function onPaper() { return !!printing || !!(paper && paper.matches); }
    var holding = 0; // until then, the re-anchoring after a resize does not overwrite where the presenter was
    /** The header names the scene in view, and turns dark over the dark scenes. */
    function follow() {
      ticking = false;
      if (!resizing && !onPaper() && Date.now() > holding) {
        shown = currentScene();
        into = Math.max(0, HEAD - shown.getBoundingClientRect().top);
      }
      var now = currentScene();
      var id = now.id;
      scenes.forEach(function (scene) { scene.classList.toggle('goes-on', scene === now && goesOn(scene)); });
      links.forEach(function (link) { link.classList.toggle('here', link.getAttribute('href') === '#' + id); });
      var line = top.offsetHeight + 1; // just below the header
      var dark = nights.some(function (night) {
        var box = night.getBoundingClientRect();
        return box.top <= line && box.bottom > line;
      });
      top.classList.toggle('on-night', dark);
    }
    window.addEventListener('scroll', function () {
      if (!onPaper()) screenY = window.scrollY;
      if (ticking) return;
      ticking = true;
      window.requestAnimationFrame(follow);
    }, { passive: true });
    follow();

    // the moving shapes of the roles run only while they can be seen
    var roles = document.querySelector('.roles');
    if (roles && 'IntersectionObserver' in window) {
      roles.classList.add('paused');
      new IntersectionObserver(function (entries) {
        roles.classList.toggle('paused', !entries[0].isIntersecting);
      }).observe(roles);
    }

    /** Copies text; where the browser refuses, the old way, and where that fails too, the text is selected. */
    var said = el('p', 'sr');
    said.setAttribute('role', 'status');
    document.body.appendChild(said);
    function copy(text, button, pre) {
      function tell(label, ms) { // a copy again says so again: its label stays its full time, and is read out again
        window.clearTimeout(button.timer);
        button.textContent = label;
        said.textContent = '';
        window.setTimeout(function () { said.textContent = label; }, 50);
        button.timer = window.setTimeout(function () { button.textContent = t('copy'); }, ms);
      }
      function done() {
        tell(t('copied'), 1400);
      }
      function fallback() {
        var area = el('textarea');
        area.value = text;
        area.setAttribute('readonly', '');
        area.style.position = 'fixed';
        area.style.opacity = '0';
        document.body.appendChild(area);
        area.select();
        var copied = false;
        try {
          copied = document.execCommand('copy');
        } catch (e) {
          copied = false;
        }
        document.body.removeChild(area);
        button.focus({ preventScroll: true });
        if (copied) return done();
        var range = document.createRange(); // the whole command, whatever its markup, without the button
        range.setStart(pre, 0);
        range.setEndBefore(button);
        window.getSelection().removeAllRanges();
        window.getSelection().addRange(range);
        tell(t('copyFailed'), 2600);
      }
      if (navigator.clipboard && navigator.clipboard.writeText) navigator.clipboard.writeText(text).then(done, fallback);
      else fallback();
    }
    all('pre[data-copy]').forEach(function (pre) {
      var text = pre.textContent;
      var button = el('button', 'copy', t('copy'));
      button.type = 'button';
      button.addEventListener('click', function () { copy(text, button, pre); });
      pre.appendChild(button);
    });

    /* stage mode, keys */
    var stageKey = $('stage-key');
    var hud = $('stage-hud');
    var help = $('help');
    var hudTimer = 0;
    var opener = null;
    var smooth = reduced ? 'auto' : 'smooth';

    function staged() {
      return document.body.classList.contains('stage');
    }
    // stage mode keeps its scene when the window changes size (full screen, another projector): the scene is the one
    // the presenter last stopped on, read before the layout changed
    var FADE = 48; // the foot fade (site.css): what lies under it is not counted as seen
    /** The scene goes on below the screen, so its foot fades (not the replay, which has fades of its own). */
    function goesOn(scene) {
      if (!staged() || scene.id === 'loop') return false;
      var r = scene.getBoundingClientRect();
      return r.bottom - parseFloat(window.getComputedStyle(scene).paddingBottom) > window.innerHeight + 8;
    }
    /** Where the screen ends for a step: its bottom, or the top of the foot fade while that shows. */
    function edge(scene) {
      return window.innerHeight - (goesOn(scene) ? FADE : 0);
    }
    // the page (not stage mode) keeps the reader's place through a resize: the scene under the header and how far into
    // it, as a fraction, taken at a known window size. Any change of size reflows the page (its sections are sized in vh
    // too), so the place is put back, unless the reader was scrolling while the size changed (a phone's address bar)
    var anchor = null;
    function resized() { return anchor && (anchor.w !== window.innerWidth || anchor.h !== window.innerHeight); }
    var restored = 0; // when the page last put itself back: that scroll is not the reader's
    var scrolledAt = 0; // when the reader last scrolled by hand
    var SCROLL_KEYS = /^(ArrowUp|ArrowDown|PageUp|PageDown|Home|End| )$/;
    function byHand(event) { // a zoom (Ctrl+wheel, a pinch, Ctrl+=) and a bare modifier key are not the reader scrolling
      if (event.ctrlKey || event.metaKey || event.altKey) return false;
      return event.type !== 'keydown' || SCROLL_KEYS.test(event.key);
    }
    ['wheel', 'touchmove', 'keydown'].forEach(function (type) {
      window.addEventListener(type, function (event) { if (byHand(event)) scrolledAt = Date.now(); }, { passive: true });
    });
    function mark() { // take the reader's place where the page is now
      var scene = scenes.filter(function (each) { // the scene under the header, not the one at mid-screen
        var box = each.getBoundingClientRect();
        return box.top <= HEAD && box.bottom > HEAD;
      })[0];
      if (!scene) return;
      var box = scene.getBoundingClientRect();
      anchor = { scene: scene, part: (HEAD - box.top) / box.height, w: window.innerWidth, h: window.innerHeight };
    }
    window.addEventListener('scroll', function () {
      if (staged() || onPaper() || resized() || Date.now() - restored < 150) return; // a reflow's scroll is not the reader's
      mark();
    }, { passive: true });
    var resizedAt = 0; // when the current run of resize events began
    var settle = 0;
    window.addEventListener('resize', function () {
      if (!resizing) resizedAt = Date.now();
      resizing = true;
      window.clearTimeout(settle);
      settle = window.setTimeout(function () {
        if (staged() && !fits()) stage(shown || undefined); // too small now (no button, no HUD there): back to the page
        if (staged() && shown) { // the same scene, and the same place in it as far as it still goes
          shown.style.paddingBottom = ''; // the room made for the old size (scenes above keep theirs: the page stays put)
          shown.scrollIntoView({ behavior: 'instant', block: 'start' }); // not smooth: the next line measures from here
          var over = shown.getBoundingClientRect().bottom - parseFloat(window.getComputedStyle(shown).paddingBottom) - window.innerHeight;
          // the same place, unless the scene's content would end in the upper part of the screen there (it fits better
          // now): then only as far as its end, with the fade's height a step may go; nowhere if it fits now
          var further = over > 8 ? into : 0;
          if (further && over + window.innerHeight - further < window.innerHeight * 0.6) further = Math.min(into, over + FADE);
          if (further) window.scrollBy({ top: further, behavior: 'instant' });
          var short = window.innerHeight - shown.getBoundingClientRect().bottom; // and the next scene never shows below it
          if (short > 0 && further) {
            shown.style.paddingBottom = parseFloat(window.getComputedStyle(shown).paddingBottom) + short + 'px';
            padded.push(shown);
          }
          holding = Date.now() + 400;
        }
        if (!staged() && resized()) {
          if (scrolledAt < resizedAt - 100) { // back to the same part of the same scene after a reflow
            var box = anchor.scene.getBoundingClientRect();
            restored = Date.now();
            window.scrollBy({ top: box.top - HEAD + anchor.part * box.height, behavior: 'instant' });
            anchor.w = window.innerWidth;
            anchor.h = window.innerHeight;
          } else mark(); // the reader moved meanwhile: their new place is the place
        }
        resizing = false;
        if (replay) replay.aim(); // the log's type changed size: its question stays in view
      }, 180);
    });
    var toggling = 0; // the re-align after a toggle, still to come
    var toggled = null; // and the scene it brings back
    function stage(target) {
      presses++;
      var on = !staged();
      var scene = target || toggled || currentScene(); // a second toggle before the re-align keeps the reader's scene
      shown = scene;
      into = 0;
      anchor = null; // the page's own place is taken again once it is scrolled
      document.body.classList.toggle('stage', on);
      stageKey.setAttribute('aria-pressed', on ? 'true' : 'false');
      stageKey.textContent = t(on ? 'stageOn' : 'stage');
      hud.hidden = !on;
      hud.classList.remove('quiet');
      window.clearTimeout(hudTimer);
      if (on) hudTimer = window.setTimeout(function () { hud.classList.add('quiet'); }, 5000);
      if (board) board.stage(on);
      if (board && on && scene.id === 'title' && board.done()) board.run();
      if (!on) padded.splice(0).forEach(function (each) { each.style.paddingBottom = ''; });
      address(scene);
      window.dispatchEvent(new Event('resize'));
      scene.scrollIntoView({ behavior: 'instant', block: 'start' }); // at once: no frame of another scene in between
      window.clearTimeout(toggling);
      toggled = scene;
      toggling = window.setTimeout(function () { toggled = null; scene.scrollIntoView({ behavior: 'instant', block: 'start' }); }, 160);
    }
    /**
     * The address follows stage mode and, in it, the scene on screen: a reload comes back to both, where the browser
     * would put the stage's scroll position back into the longer page. The page's own address is left alone.
     */
    function address(scene) {
      addressed = scene;
      if (!window.history.replaceState) return;
      var search = window.location.search.replace(/^\?/, '').split('&').filter(function (part) {
        return part && !/^stage(=|$)/.test(part);
      });
      if (staged()) search.unshift('stage'); // and only that: an entry Back brings up says what is on screen
      var url = window.location.pathname + (search.length ? '?' + search.join('&') : '') + (staged() ? '#' + scene.id : window.location.hash);
      if (url !== window.location.pathname + window.location.search + window.location.hash) window.history.replaceState(window.history.state, '', url);
    }
    var addressed = null; // the scene the address names
    window.addEventListener('scroll', function () {
      if (staged() && !resizing && !onPaper() && addressed !== currentScene()) address(currentScene());
    }, { passive: true });
    // paper is shorter than the screen (its scenes are not screen-tall), so the browser moves the scroll while it prints:
    // that is not the reader's, and afterwards the screen comes back to exactly where it was, with the same address
    function toPaper() {
      if (!printing) printing = { y: screenY };
    }
    function toScreen() {
      if (!printing || (paper && paper.matches)) return; // still laid out as paper: the switch back to the screen comes
      var y = printing.y;
      window.scrollTo({ top: y, behavior: 'instant' });
      restored = Date.now();
      window.requestAnimationFrame(function () {
        window.scrollTo({ top: y, behavior: 'instant' });
        printing = null;
        follow(); // the header named the scene from the paper's layout; the scroll may not move to say otherwise
        if (staged()) address(currentScene());
      });
    }
    window.addEventListener('beforeprint', toPaper);
    window.addEventListener('afterprint', toScreen);
    if (paper && paper.addEventListener) paper.addEventListener('change', function (event) { (event.matches ? toPaper : toScreen)(); });
    // Back and Forward bring up an entry written in the other mode, or for the scene already shown: it is put right
    window.addEventListener('popstate', function () { address(currentScene()); });
    function go(step) {
      var index = scenes.indexOf(currentScene()) + step;
      if (index < 0 || index >= scenes.length) return;
      scenes[index].scrollIntoView({ behavior: smooth, block: 'start' });
    }
    /** Brings a part of a scene into view before something happens in it, so that the audience sees it happen. */
    function show(node) {
      var box = node.getBoundingClientRect();
      var home = node.closest('[data-scene]');
      var bottom = edge(home);
      if (box.top >= HEAD + 8 && box.bottom <= bottom) return;
      var scene = home.getBoundingClientRect();
      var dy = box.bottom > bottom
        ? Math.min(box.bottom - bottom + 16, box.top - HEAD - 8) // up just enough, the top kept in view
        : box.top - HEAD - 28;
      var reach = bottom - HEAD - 28;
      dy = Math.min(dy, reach); // never past what the screen has not shown yet
      dy = Math.max(dy, scene.top - HEAD);
      if (dy > 0) dy = clear(home, dy, Math.max(1, Math.min(box.top - dy - HEAD - 4, reach - dy, 120))); // no sliver; its top stays, nothing unseen skipped
      // the nudge must not leave the target cut at the bottom: it ends on screen when its top can stay in view
      if (box.bottom - dy > bottom) {
        dy = Math.max(dy, Math.min(box.bottom - bottom + 8, box.top - HEAD - 8, reach));
        dy = clear(home, dy, Math.max(1, Math.min(box.top - dy - HEAD - 4, reach - dy, 120))); // and still no sliver
      }
      var tail = dy > 0 ? sliver(home, HEAD + dy) : 0; // a row the nudge left cut, in any column, goes up whole
      if (tail && box.top - dy - tail >= HEAD) dy += tail;
      window.scrollBy({ top: dy, behavior: smooth });
    }
    /**
     * One step of a presentation: reply OK where the page waits for a person; otherwise the rest of a scene that is
     * taller than the screen; otherwise the next scene.
     */
    var lifts = 0; // steps that brought the title's desk up from under the foot (at most two, then OK goes ahead)
    var presses = 0; // steps taken: a delayed scroll stands down once the presenter has moved on
    var moved = 0; // when the page last scrolled
    window.addEventListener('scroll', function () { moved = Date.now(); }, { passive: true });
    function advance() {
      // a press while a smooth step is still moving is dropped: it would measure the scene mid-way and pad it twice
      if (smooth === 'smooth' && Date.now() - moved < 90) return undefined;
      presses++;
      var scene = currentScene();
      var id = scene.id;
      // the first press in a scene drops the room an earlier pass gave its last stop: here, before the loop's first
      // presses go to its replies, so a scene played again and again does not grow
      if (Math.abs(scene.getBoundingClientRect().top - HEAD) < 4) scene.style.paddingBottom = '';
      if ((id === 'title' || id === 'ledger') && board && board.running()) return board.hurry();
      var item = scene.querySelector('.desk .desk-item'); // OK and its note: what the beat is about
      // a stacked title puts the question under its figure: the steps go down to it before the answer is given
      // (unless, on a portrait screen, a lift of up to half of it brings it up: then the figure stays in view for what
      // OK sets off in it)
      var unasked = id === 'title' && item && item.getBoundingClientRect().bottom > window.innerHeight
        && (window.innerHeight <= window.innerWidth
          || item.getBoundingClientRect().bottom - (window.innerHeight - FADE) + 32 > window.innerHeight / 2); // as the lift
      if (id === 'title' && board && board.waiting() && !unasked && lifts < 2) {
        // on screen but low, under the foot's fade and the stage's hints: the desk comes up whole before the answer
        var desk = item.closest('.desk').getBoundingClientRect();
        var low = window.innerHeight - FADE;
        var head = scene.querySelector('h1').getBoundingClientRect(); // the title's heading is never cut: it stays whole,
        // (a portrait screen brings OK up, not the whole desk: the smaller lift keeps the figure in view)
        var portrait = window.innerHeight > window.innerWidth; // OK alone comes up with room enough to be a step
        var lift = portrait ? item.getBoundingClientRect().bottom - low + 32 : desk.bottom - low + 16; // or the lift takes it up out of view
        if (head.bottom > HEAD && lift > head.top - HEAD - 8) lift = Math.max(lift, head.bottom - HEAD + 4);
        var art = scene.querySelector('.art'); // nor its figure's top, where OK can still come up with less
        var artTop = art ? art.getBoundingClientRect().top : 0;
        if (artTop > HEAD && artTop < HEAD + lift && artTop - HEAD - 8 >= item.getBoundingClientRect().bottom - low) lift = artTop - HEAD - 8;
        lift += sliver(scene, HEAD + lift); // and leaves no tail of a line (the eyebrow) under the header
        lift = Math.min(lift, desk.top - HEAD - 8);
        if (item.getBoundingClientRect().bottom > low && lift >= 24) { // OK itself is low: the next press would be blind
          lifts++;
          window.scrollBy({ top: lift, behavior: smooth });
          return true;
        }
      }
      if ((id === 'title' || id === 'ledger') && board && board.waiting() && !unasked) {
        lifts = 0;
        // within a screen it comes up; further down (a stacked ledger) the rows on screen take their stamps where they are
        if (id === 'ledger' && item.getBoundingClientRect().top < 2 * window.innerHeight - HEAD) show(item);
        return board.ok();
      }
      if (id === 'loop' && replay) {
        if (replay.playing()) return undefined;
        if (replay.refusing()) { // the refusal is the beat: it prints, and is read, before the run goes on
          presses--; // a press it drops does not call off bringing the refusal up
          return undefined;
        }
        if (replay.canReply() && replay.canRefuse()) { // once a ticket is printed, try to change it before going on
          if (!reduced) show(replay.firstTicket()); // with reduced motion the one scroll below does it, within a screen
          var at = presses;
          var tried = replay.refuse();
          later(900, function () { // gtaw's refusal prints under the ticket: bring it up too, unless they went on
            if (presses === at) show(replay.firstTicket());
          }); // set after the refusal's own timer, so with reduced motion it runs right after the refusal prints
          return tried;
        }
        if (replay.canReply()) {
          show($('console'));
          return replay.reply();
        }
      }
      var height = edge(scene); // the screen's bottom, or the top of its foot fade
      var box = scene.getBoundingClientRect();
      var end = box.bottom - parseFloat(window.getComputedStyle(scene).paddingBottom); // the end of its content
      if (end <= height + 8) return go(1);
      var lead = HEAD + 28; // a stop puts a block this far down, just under the header
      var reach = height - lead; // the longest step that skips nothing: the bottom of the screen comes up to the lead
      var rest = end - height;
      // the blocks on screen that are worth a step to bring up
      var stops = all('[data-stop]', scene).map(function (stop) {
        if (!stop.offsetParent) return null;
        var r = stop.getBoundingClientRect();
        // one below the screen counts too when all before it has been seen: only empty space lies between
        var before = stop.previousElementSibling;
        if (r.top > height && !(before && before.getBoundingClientRect().bottom <= height)) return null;
        return r;
      }).filter(function (r) { return r && r.top >= lead + 120; });
      // the first of them from which the rest of the scene fits on one screen goes to the top, and the scene gets the
      // room it lacks below, so the last stop reads as a slide instead of slicing a heading at the top of the screen
      for (var f = 0; f < stops.length; f++) {
        var lift = stops[f].top - lead;
        // a tail the lead's 28 px can take goes with this stop: no near-empty step after it
        var over = end - lift - height;
        if (over > 0 && over <= 28 && !sliver(scene, HEAD + lift + over)) lift += over;
        if (end - lift <= height && lift - rest <= height * 0.6) {
          var whole = lift;
          lift = clear(scene, lift); // and nothing of what is above shows as a sliver under the header
          if (lift < whole && end - lift > height && end - whole <= height && whole - lift <= 28) lift = whole; // keep the tail
          // a step the clearing shortened no longer ends the scene: the rest of it instead, a headline it cuts going whole
          if (end - lift > height) return within(scene, last(scene, rest));
          lift = Math.min(lift, window.innerHeight - HEAD); // never more than a screen: a shadow goes only when there is room
          var room = lift - rest;
          if (room > 0) {
            scene.style.paddingBottom = parseFloat(window.getComputedStyle(scene).paddingBottom) + room + 'px';
            padded.push(scene);
          }
          return within(scene, lift);
        }
      }
      for (var n = 0; n < stops.length; n++) { // otherwise the first block not seen whole
        if (stops[n].bottom > height + 8) {
          var up = stops[n].top - lead;
          var to = rest > up && rest - up <= 28 ? last(scene, rest) : clear(scene, up); // no 9 px tail
          var over = end - to - window.innerHeight; // what would still hang below a screen that no longer fades
          if (over > 0 && over <= 8) to += over; // counted as fitting, so it must be on it
          return within(scene, to);
        }
      }
      // otherwise a plain step: never past what was not on screen, never cutting a block that crosses the bottom edge
      // (it starts the next screen, from its own top rather than from a line inside it), and never a short last one
      [0.25, 0.5, 0.75].forEach(function (x) {
        var low = under(window.innerWidth * x, height - 2, scene);
        if (!low) return;
        for (var node = low; node && node !== scene; node = node.parentElement) {
          var top = node.getBoundingClientRect().top;
          if (top > lead + 80 && top < height) reach = Math.min(reach, top - lead);
        }
      });
      // a tail of up to 28 px goes with this step: the lead keeps that much room under the header, so nothing is lost
      var step = rest <= reach + 28 ? rest : Math.min(reach, rest - 120); // and leave the last step something to show
      if (step < 80) step = Math.min(reach, rest); // what is left is short: take it now, never creep
      return within(scene, step === rest ? last(scene, step) : clear(scene, step));
    }
    /** A step inside a scene: its bottom never comes above the screen's, where the next scene would show as a strip. */
    function within(scene, to) {
      var short = window.innerHeight - (scene.getBoundingClientRect().bottom - to);
      if (short > 0) {
        scene.style.paddingBottom = parseFloat(window.getComputedStyle(scene).paddingBottom) + short + 'px';
        padded.push(scene);
      }
      return window.scrollBy({ top: to, behavior: smooth });
    }
    /**
     * The block a point of a scene belongs to, for stepping: a cell of a row stacked as a card (the ledger on a narrow
     * screen) counts as its whole card. withHeads: a sheet's header strip counts as a block too.
     */
    function blockAt(hit, scene, withHeads) {
      if (!hit || !scene.contains(hit)) return null;
      var row = hit.closest('td, tr, li, p, h1, h2, h3, pre, figcaption, .strip, .role-shape, .ticket, .console-in, .console' + (withHeads ? ', .sheet-top' : ''));
      if (row && row.tagName === 'TD' && window.getComputedStyle(row.parentNode).display === 'grid') row = row.parentNode;
      // a step of the start is its label and its command: one block, so the label never goes up without its command
      if (row && row.parentNode.closest('.steps li')) row = row.parentNode.closest('.steps li');
      // stacked one above the other (a narrow stage), a role or the title's figure is a card: its padding counts
      if (!row && window.innerWidth <= 1040) row = hit.closest('.role, .art');
      return row;
    }
    /** A block's top and bottom as painted: a rotated stamp or a chip in it can reach past its box. */
    function extent(row) {
      var box = row.getBoundingClientRect();
      var top = box.top;
      var bottom = box.bottom;
      if (/^H[1-3]$/.test(row.tagName)) { // a grid may stretch a headline's box: its lines are what can be cut
        var range = document.createRange();
        range.selectNodeContents(row);
        var lines = Array.prototype.filter.call(range.getClientRects(), function (r) { return r.height > 0; });
        if (lines.length) bottom = Math.min(bottom, Math.max.apply(null, lines.map(function (r) { return r.bottom; })));
      }
      all('.stamp, .chip', row).forEach(function (stamp) {
        var r = stamp.getBoundingClientRect();
        top = Math.min(top, r.top);
        bottom = Math.max(bottom, r.bottom);
      });
      return { top: top, bottom: bottom };
    }
    /** What the scene shows at a point: overlays such as the stage HUD at the bottom are looked through. */
    function under(x, y, scene) {
      return document.elementsFromPoint(x, y).filter(function (node) { return scene.contains(node); })[0];
    }
    /**
     * The last step of a scene, to its end: a row that would end up half under the header goes all the way up, the
     * scene getting the few pixels of room that takes.
     */
    function last(scene, step) {
      var bottom = 0; // how far the step must go on to clear what it would leave under the header, its shadow too
      var box0 = 0; // and to clear the block itself
      var heading = false; // a headline cut in half is worse than a long step
      [0.25, 0.5, 0.75].forEach(function (x) {
        [-24, -2, 2].forEach(function (dy) { // -24: a block whose shadow alone crosses the line
          var cut = under(window.innerWidth * x, HEAD + dy + step, scene);
          var row = blockAt(cut, scene, true);
          if (!row || !scene.contains(row)) return;
          var box = extent(row);
          var end = box.bottom + (/\b(console|ticket)\b/.test(row.className) ? 28 : 0); // its shadow counts
          if (box.top - step < HEAD && end - step > HEAD) {
            bottom = Math.max(bottom, Math.ceil(end - step - HEAD));
            box0 = Math.max(box0, Math.ceil(box.bottom - step - HEAD));
            heading = heading || /^H[1-3]$/.test(row.tagName);
          }
        });
      });
      // the title's figure goes up to its foot, however much of it is left: its caption (the rest of the figure as a
      // block) then starts the screen
      var past = figure(scene, HEAD + step);
      if (past) { bottom = box0 = Math.min(past, window.innerHeight - HEAD - step); heading = true; } // its foot is on screen: a few px at most
      // never more than a screen in one step: the shadow goes when there is room, the block itself must
      var most = window.innerHeight - HEAD - step;
      if (bottom > most) bottom = box0 <= most ? Math.max(box0, most) : 0;
      if (bottom <= 0 || (bottom > 200 && !heading)) return step;
      scene.style.paddingBottom = parseFloat(window.getComputedStyle(scene).paddingBottom) + bottom + 'px';
      padded.push(scene);
      return step + bottom;
    }
    /**
     * A step that brings a block up to the lead leaves 28 px under the header: whatever ends in that band would show
     * as a sliver. The step goes on by up to those 28 px so that it does not (it skips nothing: that much stays room).
     */
    // keep: the step must bring something up whole, so it only nudges: by up to 40 px, or growing by at most keep px
    function clear(scene, step, keep) {
      var line = HEAD + step; // what is at this height now ends up just under the header
      var extra = 0;
      var short = 0;
      var cutBottom = 0; // the bottom of the block that would be cut mid-way
      // how much further the step may go: the lead's 28 px, and whatever a step shorter than a screen left unused
      var room = 28 + Math.max(0, edge(scene) - HEAD - 28 - step);
      [0.25, 0.5, 0.75].forEach(function (x) {
        [-24, -2, 2, 14, 26].forEach(function (dy) {
          var hit = under(window.innerWidth * x, line + dy, scene);
          var row = blockAt(hit, scene, true);
          if (!row || !scene.contains(row)) return;
          var box = extent(row);
          // a headline's underline is drawn below its box (the Chinese em): count it in
          var bottom = box.bottom + (row.tagName === 'H2' ? 0.3 * parseFloat(window.getComputedStyle(row).fontSize)
            : /\b(console|ticket)\b/.test(row.className) ? 28 : 0); // an underline or a shadow counts
          if (box.top < line && bottom > line) {
            if (bottom - line <= 28) extra = Math.max(extra, Math.ceil(bottom - line));
            else cutBottom = Math.max(cutBottom, bottom);
            if (bottom - line > 28 && line - box.top + 4 <= 200) short = Math.max(short, Math.ceil(line - box.top + 4)); // cut mid-way
          }
        });
      });
      var past = figure(scene, line); // the title's figure goes up whole
      if (past) return step + past + sliver(scene, line + past);
      // a block that the step would cut mid-way starts the screen instead: the step is shorter, nothing is skipped
      if (keep) { // the step must bring its target up: only a small nudge, whichever way is smaller
        var most = keep === true ? 40 : keep; // show() brings a target up: it may go on while the target's top stays
        var up = short && short <= 40 ? -short : 0;
        var on = cutBottom && cutBottom - line <= most ? Math.ceil(cutBottom - line) : extra; // a whole block over a tail
        if (up && (!on || -up <= on)) return step + up;
        var to = step + on;
        for (var n = 0; n < 3; n++) { // going on past one block must not leave another's tail under the header
          var tail = sliver(scene, HEAD + to);
          if (!tail || to + tail - step > most) break;
          to += tail;
        }
        return to;
      }
      if (short && step - short >= 60) {
        var back = step - short; // a block that ends just above the one that now starts the screen goes up whole
        var crumb = sliver(scene, HEAD + back);
        return crumb && crumb <= 12 ? back + crumb : back;
      }
      if (cutBottom && cutBottom - line <= room) { // or goes past it whole
        var past = step + Math.ceil(cutBottom - line);
        var tail = sliver(scene, HEAD + past); // and leaves nothing else, in another column, cut under the header
        if (!tail) return past;
        if (past + tail - step <= room && !sliver(scene, HEAD + past + tail)) return past + tail;
      }
      return step + extra;
    }
    /**
     * The title's figure, on screen down to its foot, is never left as a strip of colour under the header: how far past
     * a line its foot is (what going there skips was just shown, its caption then starts the screen), or 0.
     */
    function figure(scene, line) {
      var art = scene.querySelector('.art-stage');
      if (!art) return 0;
      var pic = art.getBoundingClientRect();
      return pic.top < line && pic.bottom > line && pic.bottom <= window.innerHeight + 4 ? Math.ceil(pic.bottom - line) : 0;
    }
    /** The tail of a block that a line leaves just under the header (up to 40 px, its shadow too), or 0. */
    function sliver(scene, line) {
      var most = 0;
      [0.25, 0.5, 0.75].forEach(function (x) {
        [-24, -2, 2].forEach(function (dy) {
          var hit = under(window.innerWidth * x, line + dy, scene);
          var row = blockAt(hit, scene, true);
          if (!row || !scene.contains(row)) return;
          var box = extent(row);
          var bottom = box.bottom + (/\b(console|ticket)\b/.test(row.className) ? 28 : 0);
          if (box.top < line && bottom - line > 0 && bottom - line <= 40) most = Math.max(most, Math.ceil(bottom - line));
        });
      });
      return most;
    }
    /** Back: to the top of the scene when part of it was stepped through, otherwise the scene before. */
    function back() {
      presses++; // a delayed scroll of the step before stands down
      var top = currentScene().getBoundingClientRect().top;
      if (top < -24) return currentScene().scrollIntoView({ behavior: smooth, block: 'start' });
      return go(-1);
    }
    function toggleHelp(show) {
      if (show === !help.hidden) return;
      help.hidden = !show;
      if (show) {
        opener = document.activeElement;
        var card = help.firstElementChild;
        card.scrollTop = 0; // the card opens at its title, wherever it was left
        var close = $('help-close');
        // focus goes where it can be seen: Close when the card shows it, else the card itself (Tab then brings Close up)
        var seen = close.getBoundingClientRect().bottom <= card.getBoundingClientRect().bottom;
        (seen ? close : card).focus({ preventScroll: true });
      } else if (opener && opener.focus) {
        opener.focus({ preventScroll: true });
        opener = null;
      }
    }

    // a modal dialog: the page behind it stays where it is; only the card scrolls, and only while it has more to show
    function hold(event) {
      var card = help.firstElementChild;
      var dy = event.deltaY || 0;
      var inCard = card.contains(event.target);
      var room = dy < 0 ? card.scrollTop > 0 : card.scrollTop + card.clientHeight < card.scrollHeight - 1;
      if (!inCard || !room || event.type === 'touchmove' && card.scrollHeight <= card.clientHeight) event.preventDefault();
    }
    help.addEventListener('wheel', hold, { passive: false });
    help.addEventListener('touchmove', hold, { passive: false });

    stageKey.addEventListener('click', function () { stage(); });
    $('help-close').addEventListener('click', function () { toggleHelp(false); });
    help.addEventListener('click', function (event) {
      if (event.target === help) toggleHelp(false);
    });

    // the other language opens at the same scene, in stage mode if this one is in it
    var languages = all('.tool[hreflang]');
    function point() {
      languages.forEach(function (link) {
        link.href = link.getAttribute('href').split(/[?#]/)[0] + (staged() ? '?stage' : '') + '#' + currentScene().id;
      });
    }
    languages.forEach(function (link) {
      ['click', 'auxclick', 'pointerdown', 'focus', 'contextmenu'].forEach(function (type) { link.addEventListener(type, point); });
    });

    document.addEventListener('keydown', function (event) {
      if (event.ctrlKey || event.metaKey || event.altKey) return;
      var target = event.target;
      if (!help.hidden) { // a modal dialog: only its own keys
        if (event.key === 'Escape') toggleHelp(false);
        else if (event.key === 'Tab') {
          event.preventDefault();
          $('help-close').focus();
          $('help-close').scrollIntoView({ block: 'nearest' });
        } else if (event.key !== 'Enter' && event.key !== ' ') {
          event.preventDefault();
          var card = help.firstElementChild; // a card taller than a small screen scrolls by keyboard too
          var by = { ArrowDown: 40, ArrowUp: -40, PageDown: card.clientHeight * 0.9, PageUp: -card.clientHeight * 0.9, End: card.scrollHeight, Home: -card.scrollHeight }[event.key];
          if (by) card.scrollTop += by;
        }
        return;
      }
      var typing = target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA' || target.isContentEditable);
      if (event.key === 'Escape') {
        if (typing) target.blur();
        return;
      }
      // in stage mode an empty reply box does not take the presenter's keys
      var presenting = { ArrowRight: 1, ArrowLeft: 1, PageDown: 1, PageUp: 1, ' ': 1 }[event.key];
      if (typing && staged() && presenting && target.id === 'reply' && !target.value.trim()) {
        target.value = '';
        target.blur();
        typing = false;
      }
      // a clicker's page keys never edit a line of text (the reply, a ticket's value): they step the deck, and what
      // was typed stays to be fixed
      if (typing && staged() && target.tagName === 'INPUT' && (event.key === 'PageDown' || event.key === 'PageUp')) {
        target.blur();
        typing = false;
      }
      if (typing) return;
      var onControl = target && (target.tagName === 'BUTTON' || target.tagName === 'A');
      switch (event.key) {
        case 'p': case 'P': if (staged() || fits()) stage(); break;
        case 'f': case 'F':
          if (document.fullscreenElement) document.exitFullscreen();
          else if (document.documentElement.requestFullscreen) document.documentElement.requestFullscreen().catch(function () {});
          break;
        case '?': toggleHelp(true); break;
        case 'g': case 'G':
          if (board && (currentScene().id === 'title' || currentScene().id === 'ledger')) board.force(currentScene());
          break;
        case 'ArrowRight': case 'PageDown':
          if (staged()) { event.preventDefault(); advance(); }
          break;
        case ' ': // in stage mode Space presents, even on a focused button (Enter still presses it)
          if (staged()) { event.preventDefault(); advance(); }
          break;
        case 'ArrowLeft': case 'PageUp':
          if (staged()) { event.preventDefault(); back(); }
          break;
        case 'Enter':
          var scene = currentScene().id;
          if (!onControl && board && (scene === 'title' || scene === 'ledger')) board.ok();
          break;
        default: return;
      }
    });
    return { stage: stage };
  }

  /** The address asks for stage mode: ?stage, ?stage=1, among other parameters too; not ?stage=0, nor ?stage-x. */
  function stageQuery() {
    return window.location.search.replace(/^\?/, '').split('&').some(function (part) {
      return /^stage(=(?!0$|false$).*)?$/.test(part);
    });
  }
  /** Stage mode is for a projector or a laptop: not for a phone, held either way. */
  function fits() {
    return window.innerWidth > 700 && window.innerHeight >= 480;
  }

  var page = setUpPage();
  setUpBoard();
  setUpReplay();
  if (stageQuery() && fits()) { // opened from the other language in stage mode, at its scene
    var at = window.location.hash ? document.getElementById(window.location.hash.slice(1)) : null;
    page.stage(at && at.hasAttribute('data-scene') ? at : null);
  } else if (window.location.hash) { // a link to a scene: the ledger above it fills its rows after load, so the scene
    // is put back under the header while the page settles, until the reader scrolls by hand
    var target = document.getElementById(window.location.hash.slice(1));
    var moved = false;
    var stop = function () { moved = true; };
    ['wheel', 'touchmove', 'keydown', 'mousedown'].forEach(function (type) { window.addEventListener(type, stop, { passive: true, once: true }); });
    var where = target ? target.getBoundingClientRect().top : 0;
    [400, 900, 1600].forEach(function (ms) {
      window.setTimeout(function () {
        if (!target || moved || document.body.classList.contains('stage')) return;
        if (Math.abs(target.getBoundingClientRect().top - where) > 2) target.scrollIntoView({ behavior: 'instant', block: 'start' });
      }, ms);
    });
  }
  // links scroll smoothly from now on; before, a link that opened the page at a scene could fight stage mode's own jump
  if (!reduced) window.setTimeout(function () { document.documentElement.classList.add('smooth'); }, 1200);
})();
