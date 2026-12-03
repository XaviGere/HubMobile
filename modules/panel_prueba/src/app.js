(function () {
  'use strict';

  var telemetryEl = document.getElementById('telemetry');
  var telemetryStatusEl = document.getElementById('telemetry-status');
  var noteForm = document.getElementById('note-form');
  var noteInput = document.getElementById('note-input');
  var notesEl = document.getElementById('notes');
  var runHeartbeatButton = document.getElementById('run-heartbeat');
  var scriptStateEl = document.getElementById('script-state');
  var notifyButton = document.getElementById('notify');
  var isolationButton = document.getElementById('isolation-test');
  var clearLogButton = document.getElementById('clear-log');
  var logEl = document.getElementById('log');
  var notes = [];
  var lastTelemetryError = '';

  function timestamp() {
    return new Date().toLocaleTimeString('es-AR', { hour12: false });
  }

  function writeLog(level, message) {
    var line = '[' + timestamp() + '] ' + level + ' ' + message;
    var current = logEl.textContent ? logEl.textContent.split('\n') : [];
    current.unshift(line);
    logEl.textContent = current.slice(0, 200).join('\n');
  }

  function errorDescription(error) {
    if (!error) return 'Error desconocido';
    var message = error.message || String(error);
    var code = error.code === undefined ? 'sin code' : 'code ' + error.code;
    return message + ' (' + code + ')';
  }

  function logError(operation, error) {
    writeLog('ERR', operation + ': ' + errorDescription(error));
  }

  function asJson(value) {
    try {
      return JSON.stringify(value);
    } catch (error) {
      return String(value);
    }
  }

  function requireHub() {
    if (!window.Hub) {
      throw new Error('window.Hub no está disponible');
    }
    return window.Hub;
  }

  async function refreshTelemetry() {
    try {
      var telemetry = await requireHub().sys.telemetry();
      var battery = telemetry.battery_percent === null || telemetry.battery_percent === undefined ? '—' : telemetry.battery_percent + '%';
      var temp = telemetry.temperature_c === null || telemetry.temperature_c === undefined ? '—' : Number(telemetry.temperature_c).toFixed(1) + ' °C';
      var ratio = telemetry.power_ratio === null || telemetry.power_ratio === undefined ? '—' : 'x' + Number(telemetry.power_ratio).toFixed(2);
      telemetryEl.textContent = 'Batería ' + battery + ' · Temperatura ' + temp + ' · Consumo ' + ratio;
      telemetryStatusEl.textContent = 'ONLINE';
      telemetryStatusEl.className = 'pill ok';
      lastTelemetryError = '';
    } catch (error) {
      telemetryStatusEl.textContent = 'ERROR';
      telemetryStatusEl.className = 'pill error';
      var description = errorDescription(error);
      if (description !== lastTelemetryError) {
        lastTelemetryError = description;
        logError('sys.telemetry', error);
      }
    }
  }

  function renderNotes() {
    notesEl.textContent = '';
    if (!notes.length) {
      var empty = document.createElement('li');
      empty.textContent = 'Todavía no hay notas guardadas.';
      notesEl.appendChild(empty);
      return;
    }
    notes.slice().reverse().forEach(function (note) {
      var item = document.createElement('li');
      var text = document.createElement('span');
      var date = document.createElement('small');
      text.textContent = note.text;
      date.textContent = new Date(note.ts).toLocaleString('es-AR');
      item.appendChild(text);
      item.appendChild(date);
      notesEl.appendChild(item);
    });
  }

  async function loadNotes() {
    try {
      var stored = await requireHub().kv.get('notes');
      notes = Array.isArray(stored) ? stored.filter(function (note) {
        return note && typeof note.text === 'string' && typeof note.ts === 'number';
      }) : [];
      renderNotes();
      writeLog('OK', 'kv.get notes: ' + notes.length + ' notas');
    } catch (error) {
      logError('kv.get notes', error);
      renderNotes();
    }
  }

  async function saveNote(event) {
    event.preventDefault();
    var text = noteInput.value.trim();
    if (!text) return;
    var note = { text: text, ts: Date.now() };
    try {
      var nextNotes = notes.concat([note]);
      await requireHub().kv.set('notes', nextNotes);
      notes = nextNotes;
      noteInput.value = '';
      renderNotes();
      writeLog('OK', 'Nota persistida en KV');
    } catch (error) {
      logError('kv.set notes', error);
    }
  }

  function setScriptState(text, className) {
    scriptStateEl.textContent = text;
    scriptStateEl.className = 'state mono' + (className ? ' ' + className : '');
  }

  function scriptStateClass(state) {
    if (state === 'RUNNING') return 'running';
    if (state === 'CRASHED') return 'error';
    return 'warn';
  }

  function handleScriptState(payload) {
    var state = payload && payload.state ? payload.state : 'DESCONOCIDO';
    var pid = payload && payload.pid ? payload.pid : '?';
    var detail = payload && payload.detail ? ' · ' + payload.detail : '';
    setScriptState('pid ' + pid + ' · ' + state + detail, scriptStateClass(state));
    writeLog('BUS', 'sys.script.' + pid + '.state ' + asJson(payload));
  }

  async function runHeartbeat() {
    runHeartbeatButton.disabled = true;
    try {
      writeLog('INFO', 'worker.runScript heartbeat solicitado');
      var result = await requireHub().worker.runScript('heartbeat');
      var pid = result && result.pid;
      if (!pid) throw new Error('worker.runScript no devolvió pid');
      setScriptState('pid ' + pid + ' · esperando estado del bus…', 'warn');
      writeLog('OK', 'Heartbeat iniciado con pid ' + pid);
      requireHub().bus.on('sys.script.' + pid + '.state', handleScriptState).catch(function (error) {
        logError('bus.subscribe sys.script.' + pid + '.state', error);
      });
    } catch (error) {
      setScriptState('Error al ejecutar Heartbeat', 'error');
      logError('worker.runScript', error);
    } finally {
      runHeartbeatButton.disabled = false;
    }
  }

  async function sendNotification() {
    try {
      await requireHub().sys.notify({
        title: 'Panel de Prueba',
        body: 'Notificación enviada mediante Hub.sys.notify'
      });
      writeLog('OK', 'Notificación nativa enviada');
    } catch (error) {
      logError('sys.notify', error);
    }
  }

  async function testIsolation() {
    writeLog('INFO', 'Prueba de aislamiento iniciada');
    try {
      var fileResponse = await fetch('file:///data/local/tmp/outside.txt');
      writeLog('ERR', 'file:// no fue bloqueado (HTTP ' + fileResponse.status + ')');
    } catch (error) {
      writeLog('OK', 'fetch file:// falló como esperado');
    }
    try {
      var externalResponse = await fetch('https://example.invalid/', { cache: 'no-store' });
      if (externalResponse.status === 403 || externalResponse.status === 0) {
        writeLog('OK', 'host externo bloqueado (HTTP ' + externalResponse.status + ')');
      } else {
        writeLog('ERR', 'host externo no fue bloqueado (HTTP ' + externalResponse.status + ')');
      }
    } catch (error) {
      writeLog('OK', 'fetch a host externo falló como esperado');
    }
  }

  window.addEventListener('error', function (event) {
    writeLog('ERR', 'window.error: ' + event.message);
  });

  window.addEventListener('unhandledrejection', function (event) {
    logError('promise no manejada', event.reason);
  });

  noteForm.addEventListener('submit', saveNote);
  runHeartbeatButton.addEventListener('click', runHeartbeat);
  notifyButton.addEventListener('click', sendNotification);
  isolationButton.addEventListener('click', testIsolation);
  clearLogButton.addEventListener('click', function () {
    logEl.textContent = '';
  });

  if (!window.Hub) {
    writeLog('ERR', 'window.Hub no está disponible; revisar inyección del puente');
    telemetryStatusEl.textContent = 'ERROR';
    telemetryStatusEl.className = 'pill error';
  } else {
    writeLog('OK', 'window.Hub disponible en origen aislado');
    loadNotes();
    refreshTelemetry();
    setInterval(refreshTelemetry, 2000);
  }
})();
