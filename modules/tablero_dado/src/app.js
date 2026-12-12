(function () {
  'use strict';

  var btnStart = document.getElementById('btnStart');
  var scriptStateEl = document.getElementById('scriptState');
  var errorBox = document.getElementById('errorBox');
  var lastRollEl = document.getElementById('lastRoll');
  var totalRollsEl = document.getElementById('totalRolls');
  var histogramEl = document.getElementById('histogram');
  var logEl = document.getElementById('log');

  var counts = [0, 0, 0, 0, 0, 0];
  var bars = [];
  var runningPid = null;

  function requireHub() {
    if (!window.Hub) throw new Error('window.Hub no está disponible');
    return window.Hub;
  }

  function timestamp() {
    return new Date().toLocaleTimeString('es-AR', { hour12: false });
  }

  function writeLog(level, message) {
    var line = '[' + timestamp() + '] ' + level + ' ' + message;
    var current = logEl.textContent ? logEl.textContent.split('\n') : [];
    current.unshift(line);
    logEl.textContent = current.slice(0, 120).join('\n');
  }

  function setScriptState(text, kind) {
    scriptStateEl.textContent = text;
    scriptStateEl.className = 'pill ' + kind;
  }

  function showError(message) {
    errorBox.textContent = message;
    errorBox.classList.remove('hidden');
  }

  function clearError() {
    errorBox.classList.add('hidden');
    errorBox.textContent = '';
  }

  function buildHistogram() {
    histogramEl.textContent = '';
    bars = [];
    for (var i = 0; i < 6; i += 1) {
      var column = document.createElement('div');
      column.className = 'bar-column';
      var count = document.createElement('span');
      count.className = 'bar-count';
      count.textContent = '0';
      var bar = document.createElement('div');
      bar.className = 'bar';
      bar.style.height = '3px';
      var label = document.createElement('span');
      label.className = 'bar-label';
      label.textContent = String(i + 1);
      column.appendChild(count);
      column.appendChild(bar);
      column.appendChild(label);
      histogramEl.appendChild(column);
      bars.push({ bar: bar, count: count });
    }
  }

  function renderHistogram() {
    var max = 1;
    for (var i = 0; i < 6; i += 1) {
      if (counts[i] > max) max = counts[i];
    }
    for (var j = 0; j < 6; j += 1) {
      var height = counts[j] === 0 ? 3 : Math.max(8, Math.round((counts[j] / max) * 100));
      bars[j].bar.style.height = height + 'px';
      bars[j].count.textContent = String(counts[j]);
    }
  }

  async function saveCounts() {
    try {
      await requireHub().kv.set('histograma', counts);
    } catch (error) {
      writeLog('ERR', 'kv.set histograma: ' + (error.message || error));
    }
  }

  async function loadCounts() {
    try {
      var stored = await requireHub().kv.get('histograma');
      if (Array.isArray(stored) && stored.length === 6 && stored.every(function (n) { return Number.isFinite(n) && n >= 0; })) {
        counts = stored.slice();
      }
      renderHistogram();
    } catch (error) {
      writeLog('ERR', 'kv.get histograma: ' + (error.message || error));
    }
  }

  function handleRoll(payload) {
    if (!payload || !Number.isFinite(payload.valor)) return;
    var valor = payload.valor;
    if (valor < 1 || valor > 6) return;
    lastRollEl.textContent = String(valor);
    totalRollsEl.textContent = Number.isFinite(payload.total) ? String(payload.total) : '—';
    counts[valor - 1] += 1;
    renderHistogram();
    saveCounts();
    writeLog('INFO', 'Tirada: ' + valor + ' (total ' + (payload.total === undefined ? '?' : payload.total) + ')');
  }

  function handleScriptState(payload) {
    var state = payload && payload.state ? String(payload.state) : 'UNKNOWN';
    if (state === 'RUNNING') {
      setScriptState('RUNNING', 'ok');
    } else if (state === 'STOPPED' || state === 'CRASHED' || state === 'KILLED') {
      setScriptState(state, state === 'CRASHED' || state === 'KILLED' ? 'error' : 'idle');
      runningPid = null;
    } else {
      setScriptState(state, 'idle');
    }
    writeLog('BUS', 'estado del script: ' + state);
  }

  function subscribeBus() {
    var hub = requireHub();
    hub.bus.on('dado.tirada', handleRoll).catch(function (error) {
      writeLog('ERR', 'bus.on dado.tirada: ' + (error.message || error));
    });
  }

  function watchScriptState(pid) {
    requireHub().bus.on('sys.script.' + pid + '.state', handleScriptState).catch(function (error) {
      writeLog('ERR', 'bus.on estado script: ' + (error.message || error));
    });
  }

  async function startDice() {
    btnStart.disabled = true;
    clearError();
    try {
      writeLog('INFO', 'worker.runScript dado solicitado');
      var result = await requireHub().worker.runScript('dado');
      var pid = result && result.pid;
      if (!pid) throw new Error('worker.runScript no devolvió pid');
      runningPid = pid;
      setScriptState('RUNNING', 'ok');
      writeLog('OK', 'Dado iniciado con pid ' + pid);
      watchScriptState(pid);
    } catch (error) {
      var message = error && error.message ? error.message : String(error);
      writeLog('ERR', 'worker.runScript: ' + message);
      setScriptState('ERROR', 'error');
      showError(
        'No se pudo iniciar el script "dado". Si todavía no lo instalaste, ' +
        'abrilo desde la pestaña Store del Hub e instalalo primero. Detalle: ' + message
      );
    } finally {
      btnStart.disabled = false;
    }
  }

  window.addEventListener('unhandledrejection', function (event) {
    writeLog('ERR', 'promise no manejada: ' + (event.reason && event.reason.message ? event.reason.message : event.reason));
  });

  btnStart.addEventListener('click', startDice);

  buildHistogram();
  if (!window.Hub) {
    setScriptState('ERROR', 'error');
    showError('window.Hub no está disponible; revisar inyección del puente.');
    writeLog('ERR', 'window.Hub no está disponible');
  } else {
    writeLog('OK', 'window.Hub disponible');
    loadCounts();
    try {
      subscribeBus();
    } catch (error) {
      writeLog('ERR', 'bus: ' + (error.message || error));
    }
  }
})();
