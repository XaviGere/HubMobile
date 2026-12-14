(function () {
  'use strict';

  var TWO_PI = Math.PI * 2;
  var TWO_32 = 4294967296;
  var STORAGE_KEY = 'azar_config';

  var els = {
    backMenu: document.getElementById('back-menu'),
    menuScreen: document.getElementById('menu-screen'),
    diceScreen: document.getElementById('dice-screen'),
    wheelScreen: document.getElementById('wheel-screen'),
    diceFaces: document.getElementById('dice-faces'),
    diceInterval: document.getElementById('dice-interval'),
    diceRoll: document.getElementById('dice-roll'),
    diceAuto: document.getElementById('dice-auto'),
    diceReset: document.getElementById('dice-reset'),
    diceResult: document.getElementById('dice-result'),
    diceStatus: document.getElementById('dice-status'),
    diceCount: document.getElementById('dice-count'),
    diceHistory: document.getElementById('dice-history'),
    wheelCanvas: document.getElementById('wheel-canvas'),
    wheelWinner: document.getElementById('wheel-winner'),
    wheelStatus: document.getElementById('wheel-status'),
    wheelInterval: document.getElementById('wheel-interval'),
    eliminationMode: document.getElementById('elimination-mode'),
    wheelSpin: document.getElementById('wheel-spin'),
    wheelAuto: document.getElementById('wheel-auto'),
    wheelReset: document.getElementById('wheel-reset'),
    optionForm: document.getElementById('option-form'),
    optionInput: document.getElementById('option-input'),
    fillForm: document.getElementById('fill-form'),
    fillCount: document.getElementById('fill-count'),
    optionsList: document.getElementById('options-list'),
    eliminationOrder: document.getElementById('elimination-order'),
    eliminationCount: document.getElementById('elimination-count')
  };

  var config = {
    diceFaces: 6,
    diceIntervalMs: 1000,
    wheelIntervalMs: 1000,
    elimination: false,
    wheelOptions: ['1', '2', '3', '4', '5', '6'],
    wheelOriginalOptions: null
  };

  var dice = {
    rolling: false,
    auto: false,
    timer: null,
    count: 0,
    history: []
  };

  var wheel = {
    spinning: false,
    auto: false,
    timer: null,
    rotation: 0,
    winner: null,
    order: []
  };

  var staticWheelCanvas = document.createElement('canvas');
  var staticWheelKey = '';

  var saveTimer = null;

  function positiveInt(value, fallback, minimum) {
    var number = Number(value);
    if (!Number.isFinite(number) || Math.floor(number) !== number || number < minimum) {
      return fallback;
    }
    return number;
  }

  function intervalMs(value, fallback) {
    var number = Number(value);
    if (!Number.isFinite(number) || number < 0.2) return fallback;
    return Math.round(number * 1000);
  }

  function cleanOptions(value) {
    if (!Array.isArray(value)) return null;
    var options = value.map(function (item) {
      return String(item).trim();
    }).filter(function (item) {
      return item.length > 0;
    });
    return options.length >= 1 ? options : null;
  }

  function persistableConfig() {
    return {
      diceFaces: config.diceFaces,
      diceIntervalMs: config.diceIntervalMs,
      wheelIntervalMs: config.wheelIntervalMs,
      elimination: config.elimination,
      wheelOptions: config.wheelOptions.slice(),
      wheelOriginalOptions: Array.isArray(config.wheelOriginalOptions) ? config.wheelOriginalOptions.slice() : null
    };
  }

  function hubOrNull() {
    return window.Hub || null;
  }

  function scheduleSave() {
    if (!hubOrNull()) return;
    clearTimeout(saveTimer);
    saveTimer = setTimeout(saveConfig, 180);
  }

  async function saveConfig() {
    var hub = hubOrNull();
    if (!hub) return;
    try {
      await hub.kv.set(STORAGE_KEY, persistableConfig());
    } catch (error) {
      setStatus(els.wheelStatus, 'No se pudo guardar la configuración', 'error');
    }
  }

  async function loadConfig() {
    var hub = hubOrNull();
    if (!hub) return;
    try {
      var stored = await hub.kv.get(STORAGE_KEY);
      if (!stored || typeof stored !== 'object') return;
      config.diceFaces = positiveInt(stored.diceFaces, config.diceFaces, 2);
      config.diceIntervalMs = intervalMs(stored.diceIntervalMs / 1000, config.diceIntervalMs);
      config.wheelIntervalMs = intervalMs(stored.wheelIntervalMs / 1000, config.wheelIntervalMs);
      config.elimination = stored.elimination === true;
      var options = cleanOptions(stored.wheelOptions);
      if (options) config.wheelOptions = options;
      var original = cleanOptions(stored.wheelOriginalOptions);
      config.wheelOriginalOptions = config.elimination && original ? original : null;
      syncInputs();
      renderOptions();
      renderEliminationOrder();
      drawWheel();
    } catch (error) {
      setStatus(els.wheelStatus, 'No se pudo leer la configuración guardada', 'error');
    }
  }

  function randomInt(max) {
    max = Math.floor(max);
    if (!Number.isFinite(max) || max < 1) return 1;
    if (max > TWO_32 || !window.crypto || !window.crypto.getRandomValues) {
      return Math.floor(Math.random() * max) + 1;
    }
    var values = new Uint32Array(1);
    var limit = TWO_32 - (TWO_32 % max);
    do {
      window.crypto.getRandomValues(values);
    } while (values[0] >= limit);
    return (values[0] % max) + 1;
  }

  function positiveMod(value, modulo) {
    return ((value % modulo) + modulo) % modulo;
  }

  function setStatus(element, text, kind) {
    element.textContent = text;
    element.className = 'status-text' + (kind ? ' ' + kind : '');
  }

  function showScreen(mode) {
    var menu = mode === 'menu';
    els.menuScreen.hidden = !menu;
    els.diceScreen.hidden = mode !== 'dice';
    els.wheelScreen.hidden = mode !== 'wheel';
    els.backMenu.hidden = menu;
    if (mode === 'wheel') {
      requestAnimationFrame(drawWheel);
    }
  }

  function syncInputs() {
    els.diceFaces.value = String(config.diceFaces);
    els.diceInterval.value = (config.diceIntervalMs / 1000).toFixed(1).replace(/\.0$/, '');
    els.wheelInterval.value = (config.wheelIntervalMs / 1000).toFixed(1).replace(/\.0$/, '');
    els.eliminationMode.checked = config.elimination;
  }

  function readDiceConfig() {
    var faces = Number(els.diceFaces.value);
    if (!Number.isFinite(faces) || Math.floor(faces) !== faces || faces < 2) {
      els.diceFaces.value = String(config.diceFaces);
      setStatus(els.diceStatus, 'Las caras tienen que ser un entero mayor o igual a 2', 'error');
      return false;
    }
    var seconds = Number(els.diceInterval.value);
    if (!Number.isFinite(seconds) || seconds < 0.2) {
      els.diceInterval.value = (config.diceIntervalMs / 1000).toFixed(1);
      setStatus(els.diceStatus, 'El intervalo mínimo es 0,2 segundos', 'error');
      return false;
    }
    config.diceFaces = faces;
    config.diceIntervalMs = Math.round(seconds * 1000);
    return true;
  }

  function readWheelInterval() {
    var seconds = Number(els.wheelInterval.value);
    if (!Number.isFinite(seconds) || seconds < 0.2) {
      els.wheelInterval.value = (config.wheelIntervalMs / 1000).toFixed(1);
      setStatus(els.wheelStatus, 'El intervalo mínimo es 0,2 segundos', 'error');
      return false;
    }
    config.wheelIntervalMs = Math.round(seconds * 1000);
    return true;
  }

  function renderDiceHistory() {
    els.diceCount.textContent = dice.count + (dice.count === 1 ? ' tirada' : ' tiradas');
    els.diceHistory.textContent = '';
    if (!dice.history.length) {
      var empty = document.createElement('span');
      empty.className = 'chip empty';
      empty.textContent = 'Sin tiradas todavía';
      els.diceHistory.appendChild(empty);
      return;
    }
    dice.history.slice(0, 40).forEach(function (value) {
      var chip = document.createElement('span');
      chip.className = 'chip mono';
      chip.textContent = String(value);
      els.diceHistory.appendChild(chip);
    });
  }

  function finishDiceRoll(value) {
    dice.rolling = false;
    dice.count += 1;
    dice.history.unshift(value);
    dice.history = dice.history.slice(0, 120);
    els.diceResult.textContent = String(value);
    els.diceResult.classList.remove('rolling');
    setStatus(els.diceStatus, 'Salió ' + value, 'ok');
    renderDiceHistory();
  }

  function rollDice() {
    if (dice.rolling || !readDiceConfig()) return;
    dice.rolling = true;
    var finalValue = randomInt(config.diceFaces);
    var ticks = 0;
    els.diceResult.classList.add('rolling');
    setStatus(els.diceStatus, 'Tirando…');
    var animation = setInterval(function () {
      ticks += 1;
      els.diceResult.textContent = String(randomInt(config.diceFaces));
      if (ticks >= 4) {
        clearInterval(animation);
        finishDiceRoll(finalValue);
      }
    }, 45);
  }

  function stopDiceAuto() {
    dice.auto = false;
    clearInterval(dice.timer);
    dice.timer = null;
    els.diceAuto.textContent = 'Automático';
  }

  function toggleDiceAuto() {
    if (dice.auto) {
      stopDiceAuto();
      setStatus(els.diceStatus, 'Modo automático detenido');
      return;
    }
    if (!readDiceConfig()) return;
    dice.auto = true;
    els.diceAuto.textContent = 'Detener';
    rollDice();
    dice.timer = setInterval(rollDice, config.diceIntervalMs);
  }

  function resetDice() {
    stopDiceAuto();
    dice.count = 0;
    dice.history = [];
    els.diceResult.textContent = '—';
    setStatus(els.diceStatus, 'Historial reiniciado');
    renderDiceHistory();
  }

  function palette(index) {
    var colors = ['#334155', '#475569', '#1E293B', '#3F3F46', '#273449', '#52525B'];
    return colors[index % colors.length];
  }

  function truncateWheelLabel(text, count) {
    var limit = count > 40 ? 8 : count > 18 ? 12 : 18;
    return text.length > limit ? text.slice(0, limit - 1) + '…' : text;
  }

  function renderStaticWheel(options, size) {
    var key = JSON.stringify(options);
    if (key === staticWheelKey && staticWheelCanvas.width === size) return;
    staticWheelKey = key;
    staticWheelCanvas.width = size;
    staticWheelCanvas.height = size;

    var ctx = staticWheelCanvas.getContext('2d');
    var center = size / 2;
    var radius = center - 18;
    ctx.clearRect(0, 0, size, size);
    ctx.save();
    ctx.translate(center, center);

    if (!options.length) {
      ctx.beginPath();
      ctx.arc(0, 0, radius, 0, TWO_PI);
      ctx.fillStyle = '#101318';
      ctx.fill();
    } else {
      var arc = TWO_PI / options.length;
      for (var i = 0; i < options.length; i += 1) {
        ctx.beginPath();
        ctx.moveTo(0, 0);
        ctx.arc(0, 0, radius, i * arc, (i + 1) * arc);
        ctx.closePath();
        ctx.fillStyle = palette(i);
        ctx.fill();
      }
      ctx.beginPath();
      ctx.arc(0, 0, radius, 0, TWO_PI);
      ctx.lineWidth = 7;
      ctx.strokeStyle = '#0F1115';
      ctx.stroke();

      if (options.length <= 90) {
        ctx.fillStyle = '#E5E7EB';
        ctx.textAlign = 'right';
        ctx.textBaseline = 'middle';
        ctx.font = (options.length > 40 ? 17 : 22) + 'px system-ui, sans-serif';
        for (var labelIndex = 0; labelIndex < options.length; labelIndex += 1) {
          ctx.save();
          ctx.rotate((labelIndex + 0.5) * arc);
          ctx.fillText(truncateWheelLabel(options[labelIndex], options.length), radius - 18, 0);
          ctx.restore();
        }
      }
    }

    ctx.beginPath();
    ctx.arc(0, 0, 42, 0, TWO_PI);
    ctx.fillStyle = '#0F1115';
    ctx.fill();
    ctx.lineWidth = 2;
    ctx.strokeStyle = '#242933';
    ctx.stroke();
    ctx.restore();
  }

  function drawWheel() {
    var canvas = els.wheelCanvas;
    var ctx = canvas.getContext('2d');
    var size = canvas.width;
    var center = size / 2;
    renderStaticWheel(config.wheelOptions, size);

    ctx.clearRect(0, 0, size, size);
    ctx.save();
    ctx.translate(center, center);
    ctx.rotate(wheel.rotation);
    ctx.drawImage(staticWheelCanvas, -center, -center);
    ctx.restore();

    ctx.beginPath();
    ctx.moveTo(center - 17, 4);
    ctx.lineTo(center + 17, 4);
    ctx.lineTo(center, 46);
    ctx.closePath();
    ctx.fillStyle = '#F59E0B';
    ctx.fill();
  }

  function normalizeOptionsInPlace() {
    var cleaned = cleanOptions(config.wheelOptions) || [];
    config.wheelOptions = cleaned;
    return cleaned;
  }

  function renderOptions() {
    els.optionsList.textContent = '';
    config.wheelOptions.forEach(function (option, index) {
      var row = document.createElement('div');
      row.className = 'option-row';

      var number = document.createElement('span');
      number.className = 'option-index mono';
      number.textContent = String(index + 1);

      var input = document.createElement('input');
      input.type = 'text';
      input.maxLength = 120;
      input.value = option;
      input.setAttribute('aria-label', 'Opción ' + (index + 1));
      input.addEventListener('input', function () {
        config.wheelOptions[index] = input.value;
        scheduleSave();
      });
      input.addEventListener('change', function () {
        if (!input.value.trim()) {
          input.value = option;
          config.wheelOptions[index] = option;
        } else {
          config.wheelOptions[index] = input.value.trim();
          input.value = config.wheelOptions[index];
          resetEliminationSnapshot();
        }
        scheduleSave();
        drawWheel();
      });

      var remove = document.createElement('button');
      remove.type = 'button';
      remove.textContent = 'Borrar';
      remove.disabled = config.wheelOptions.length <= 2 || wheel.spinning;
      remove.addEventListener('click', function () {
        if (wheel.spinning || config.wheelOptions.length <= 2) return;
        stopWheelAuto();
        config.wheelOptions.splice(index, 1);
        resetEliminationSnapshot();
        renderOptions();
        drawWheel();
        scheduleSave();
      });

      row.appendChild(number);
      row.appendChild(input);
      row.appendChild(remove);
      els.optionsList.appendChild(row);
    });
  }

  function resetEliminationSnapshot() {
    if (!config.elimination) return;
    config.wheelOriginalOptions = normalizeOptionsInPlace().slice();
    wheel.order = [];
    renderEliminationOrder();
  }

  function renderEliminationOrder() {
    els.eliminationCount.textContent = String(wheel.order.length);
    els.eliminationOrder.textContent = '';
    if (!wheel.order.length) {
      var empty = document.createElement('span');
      empty.className = 'chip empty';
      empty.textContent = config.elimination ? 'Todavía no salió nadie' : 'Modo eliminación apagado';
      els.eliminationOrder.appendChild(empty);
      return;
    }
    wheel.order.forEach(function (option, index) {
      var chip = document.createElement('span');
      chip.className = 'chip mono';
      chip.textContent = (index + 1) + '. ' + option;
      els.eliminationOrder.appendChild(chip);
    });
  }

  function stopWheelAuto() {
    wheel.auto = false;
    clearTimeout(wheel.timer);
    wheel.timer = null;
    els.wheelAuto.textContent = 'Automático';
  }

  function finishElimination(winnerIndex, winnerLabel) {
    if (!config.elimination) return false;
    if (!Array.isArray(config.wheelOriginalOptions)) {
      config.wheelOriginalOptions = config.wheelOptions.slice();
    }
    wheel.order.push(winnerLabel);
    config.wheelOptions.splice(winnerIndex, 1);
    renderEliminationOrder();
    renderOptions();
    scheduleSave();

    if (config.wheelOptions.length === 1) {
      stopWheelAuto();
      var finalWinner = config.wheelOptions[0];
      els.wheelWinner.textContent = finalWinner;
      setStatus(els.wheelStatus, 'Ganador final: ' + finalWinner, 'ok');
      return true;
    }
    return false;
  }

  function spinWheel() {
    if (wheel.spinning) return;
    if (!readWheelInterval()) return;
    var options = normalizeOptionsInPlace();
    if (options.length < 2) {
      setStatus(els.wheelStatus, 'Agregá al menos 2 opciones para girar', 'error');
      stopWheelAuto();
      renderOptions();
      drawWheel();
      return;
    }

    wheel.spinning = true;
    wheel.winner = null;
    setStatus(els.wheelStatus, 'Girando…');

    var winnerIndex = randomInt(options.length) - 1;
    var winnerLabel = options[winnerIndex];
    var arc = TWO_PI / options.length;
    var desired = -Math.PI / 2 - (winnerIndex + 0.5) * arc;
    var delta = positiveMod(desired - wheel.rotation, TWO_PI);
    var startRotation = wheel.rotation;
    var targetRotation = startRotation + TWO_PI * 5 + delta;
    var duration = 2400;
    var startedAt = performance.now();

    function frame(now) {
      var progress = Math.min(1, (now - startedAt) / duration);
      var eased = 1 - Math.pow(1 - progress, 4);
      wheel.rotation = startRotation + (targetRotation - startRotation) * eased;
      drawWheel();
      if (progress < 1) {
        requestAnimationFrame(frame);
        return;
      }
      wheel.rotation = positiveMod(targetRotation, TWO_PI);
      wheel.spinning = false;
      wheel.winner = winnerLabel;
      els.wheelWinner.textContent = winnerLabel;
      var ended = finishElimination(winnerIndex, winnerLabel);
      if (!ended) {
        setStatus(els.wheelStatus, 'Salió ' + winnerLabel, 'ok');
      }
      drawWheel();
      if (wheel.auto && !ended) {
        clearTimeout(wheel.timer);
        wheel.timer = setTimeout(spinWheel, config.wheelIntervalMs);
      }
    }

    requestAnimationFrame(frame);
  }

  function toggleWheelAuto() {
    if (wheel.auto) {
      stopWheelAuto();
      setStatus(els.wheelStatus, 'Modo automático detenido');
      return;
    }
    if (!readWheelInterval()) return;
    wheel.auto = true;
    els.wheelAuto.textContent = 'Detener';
    spinWheel();
  }

  function resetWheel() {
    stopWheelAuto();
    if (Array.isArray(config.wheelOriginalOptions) && config.wheelOriginalOptions.length) {
      config.wheelOptions = config.wheelOriginalOptions.slice();
    }
    wheel.order = [];
    wheel.winner = null;
    wheel.rotation = 0;
    els.wheelWinner.textContent = '—';
    setStatus(els.wheelStatus, 'Ruleta reiniciada');
    renderOptions();
    renderEliminationOrder();
    drawWheel();
    scheduleSave();
  }

  function addOption(event) {
    event.preventDefault();
    if (wheel.spinning) return;
    var text = els.optionInput.value.trim();
    if (!text) return;
    stopWheelAuto();
    config.wheelOptions.push(text);
    resetEliminationSnapshot();
    els.optionInput.value = '';
    renderOptions();
    drawWheel();
    scheduleSave();
  }

  function fillWithNumbers(event) {
    event.preventDefault();
    if (wheel.spinning) return;
    var count = Number(els.fillCount.value);
    if (!Number.isFinite(count) || Math.floor(count) !== count || count < 2) {
      setStatus(els.wheelStatus, 'N tiene que ser un entero mayor o igual a 2', 'error');
      return;
    }
    stopWheelAuto();
    config.wheelOptions = [];
    for (var index = 1; index <= count; index += 1) {
      config.wheelOptions.push(String(index));
    }
    wheel.order = [];
    config.wheelOriginalOptions = config.elimination ? config.wheelOptions.slice() : null;
    renderOptions();
    renderEliminationOrder();
    drawWheel();
    scheduleSave();
    setStatus(els.wheelStatus, 'Ruleta rellenada con números de 1 a ' + count);
  }

  document.querySelectorAll('.menu-option').forEach(function (button) {
    button.addEventListener('click', function () {
      showScreen(button.getAttribute('data-mode'));
    });
  });

  els.backMenu.addEventListener('click', function () {
    stopDiceAuto();
    stopWheelAuto();
    showScreen('menu');
  });

  els.diceFaces.addEventListener('change', function () {
    if (readDiceConfig()) scheduleSave();
  });
  els.diceInterval.addEventListener('change', function () {
    if (readDiceConfig()) scheduleSave();
    if (dice.auto) {
      clearInterval(dice.timer);
      dice.timer = setInterval(rollDice, config.diceIntervalMs);
    }
  });
  els.diceRoll.addEventListener('click', rollDice);
  els.diceAuto.addEventListener('click', toggleDiceAuto);
  els.diceReset.addEventListener('click', resetDice);

  els.wheelInterval.addEventListener('change', function () {
    if (readWheelInterval()) scheduleSave();
  });
  els.eliminationMode.addEventListener('change', function () {
    config.elimination = els.eliminationMode.checked;
    if (config.elimination && !Array.isArray(config.wheelOriginalOptions)) {
      config.wheelOriginalOptions = config.wheelOptions.slice();
    }
    if (!config.elimination) {
      config.wheelOriginalOptions = null;
      wheel.order = [];
    }
    renderEliminationOrder();
    scheduleSave();
  });
  els.wheelSpin.addEventListener('click', spinWheel);
  els.wheelAuto.addEventListener('click', toggleWheelAuto);
  els.wheelReset.addEventListener('click', resetWheel);
  els.optionForm.addEventListener('submit', addOption);
  els.fillForm.addEventListener('submit', fillWithNumbers);

  window.addEventListener('resize', drawWheel);

  syncInputs();
  renderDiceHistory();
  renderOptions();
  renderEliminationOrder();
  drawWheel();
  loadConfig();
})();
