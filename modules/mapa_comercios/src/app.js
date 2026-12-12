(function () {
  'use strict';

  var ESTADOS = Object.freeze([
    { id: 'pendiente', label: 'Pendiente', color: '#64748B' },
    { id: 'visitado', label: 'Visitado', color: '#3B82F6' },
    { id: 'interesado', label: 'Interesado', color: '#F59E0B' },
    { id: 'para_colocar', label: 'Para colocar', color: '#A855F7' },
    { id: 'contratado', label: 'Contratado', color: '#22C55E' },
    { id: 'rechazado', label: 'Rechazado', color: '#EF4444' },
    { id: 'volver_despues', label: 'Volver después', color: '#06B6D4' }
  ]);

  var ESTADO_POR_ID = Object.freeze(ESTADOS.reduce(function (acc, estado) {
    acc[estado.id] = estado;
    return acc;
  }, {}));

  var DEFAULT_CENTER = { lat: -32.9468, lng: -60.6393, zoom: 13 };
  var TILE_URL = 'https://tile.openstreetmap.org/{z}/{x}/{y}.png';
  var OVERPASS_ENDPOINTS = Object.freeze([
    'https://ovp.dresel.systems/api-sa/interpreter',
    'https://overpass.private.coffee/api/interpreter',
    'https://maps.mail.ru/osm/tools/overpass/api/interpreter',
    'https://overpass-api.de/api/interpreter'
  ]);
  var OVERPASS_CACHE_TTL_MS = 10 * 60 * 1000;
  var INDEX_KEY = 'index';
  var VIEW_KEY = 'view';
  var LISTS_KEY = 'lists';
  var ACTIVE_LIST_KEY = 'active_list';
  var PROSPECT_PREFIX = 'p:';

  var dom = {};
  var map = null;
  var canvasRenderer = null;
  var prospectLayer = null;
  var suggestionLayer = null;
  var userMarker = null;
  var prospects = new Map();
  var lists = [];
  var activeListId = null;
  var suggestions = [];
  var stateFilter = null;
  var searchText = '';
  var toastTimer = null;
  var tileErrorShown = false;
  var saveViewTimer = null;
  var overpassCache = new Map();
  var lastWorkingOverpassEndpoint = null;

  document.addEventListener('DOMContentLoaded', init);

  async function init() {
    cacheDom();
    bindStaticEvents();
    var savedView = null;
    try {
      savedView = normalizeView(await kvGet(VIEW_KEY));
      await loadData();
    } catch (error) {
      console.error(error);
      toast('No se pudieron cargar los datos locales; la app seguirá disponible');
    }

    initMap(savedView);
    renderAll();

    if (!savedView) {
      locateUser({ silent: true });
    }
  }

  function cacheDom() {
    dom.map = document.getElementById('map');
    dom.btnLocate = document.getElementById('btnLocate');
    dom.btnSearchHere = document.getElementById('btnSearchHere');
    dom.btnToggleList = document.getElementById('btnToggleList');
    dom.btnExport = document.getElementById('btnExport');
    dom.btnClearSuggestions = document.getElementById('btnClearSuggestions');
    dom.filterBar = document.getElementById('filterBar');
    dom.listPanel = document.getElementById('listPanel');
    dom.btnCloseList = document.getElementById('btnCloseList');
    dom.listSummary = document.getElementById('listSummary');
    dom.listsChips = document.getElementById('listsChips');
    dom.btnNewList = document.getElementById('btnNewList');
    dom.btnManageLists = document.getElementById('btnManageLists');
    dom.searchInput = document.getElementById('searchInput');
    dom.prospectList = document.getElementById('prospectList');
    dom.sheetBackdrop = document.getElementById('sheetBackdrop');
    dom.bottomSheet = document.getElementById('bottomSheet');
    dom.toast = document.getElementById('toast');
  }

  function bindStaticEvents() {
    dom.btnLocate.addEventListener('click', function () {
      locateUser({ silent: false });
    });
    dom.btnSearchHere.addEventListener('click', searchBusinessesHere);
    dom.btnToggleList.addEventListener('click', toggleList);
    dom.btnCloseList.addEventListener('click', closeList);
    dom.btnExport.addEventListener('click', openExportSheet);
    dom.btnClearSuggestions.addEventListener('click', clearSuggestions);
    dom.btnNewList.addEventListener('click', openNewListSheet);
    dom.btnManageLists.addEventListener('click', openManageListsSheet);
    dom.searchInput.addEventListener('input', function () {
      searchText = dom.searchInput.value.trim();
      renderList();
    });
    dom.sheetBackdrop.addEventListener('click', closeSheet);
    document.addEventListener('click', function (event) {
      var action = event.target.closest('[data-action="nuevo-manual"]');
      if (!action) return;
      var lat = Number(action.getAttribute('data-lat'));
      var lng = Number(action.getAttribute('data-lng'));
      if (!Number.isFinite(lat) || !Number.isFinite(lng)) return;
      if (map) map.closePopup();
      openProspectForm({
        lat: lat,
        lng: lng,
        origen: { tipo: 'manual' }
      });
    });
  }

  function initMap(savedView) {
    var center = savedView || DEFAULT_CENTER;
    map = L.map(dom.map, {
      zoomControl: false,
      attributionControl: true,
      maxZoom: 19,
      preferCanvas: true
    }).setView([center.lat, center.lng], center.zoom);

    L.control.zoom({ position: 'bottomright' }).addTo(map);
    canvasRenderer = L.canvas({ padding: 0.5 });

    var tiles = L.tileLayer(TILE_URL, {
      maxZoom: 19,
      attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors'
    });
    tiles.on('tileerror', function () {
      if (tileErrorShown) return;
      tileErrorShown = true;
      toast('Sin teselas de mapa: los prospectos y la lista siguen disponibles');
    });
    tiles.addTo(map);

    prospectLayer = L.layerGroup().addTo(map);
    suggestionLayer = L.layerGroup().addTo(map);

    map.on('contextmenu', function (event) {
      var lat = roundCoordinate(event.latlng.lat);
      var lng = roundCoordinate(event.latlng.lng);
      var content = '<button class="popup-action" type="button" data-action="nuevo-manual" data-lat="' + lat + '" data-lng="' + lng + '">Nuevo comercio aquí</button>';
      L.popup({ closeButton: true, autoClose: true })
        .setLatLng(event.latlng)
        .setContent(content)
        .openOn(map);
    });
    map.on('moveend', scheduleSaveView);
  }

  async function locateUser(options) {
    if (!map || !window.Hub || !window.Hub.sys || typeof window.Hub.sys.location !== 'function') {
      if (!options.silent) toast('Ubicación no disponible en este dispositivo');
      return;
    }
    dom.btnLocate.disabled = true;
    try {
      var location = await window.Hub.sys.location();
      var lat = Number(location && location.lat);
      var lng = Number(location && location.lng);
      if (!Number.isFinite(lat) || !Number.isFinite(lng)) {
        throw new Error('Ubicación inválida');
      }
      setUserLocation(lat, lng);
      map.setView([lat, lng], Math.max(map.getZoom(), 16));
      if (!options.silent) toast('Ubicación centrada');
    } catch (error) {
      console.warn('sys.location falló', error);
      if (!options.silent) {
        var message = error && error.code === -32001
          ? 'Permiso de ubicación denegado'
          : 'No se pudo obtener la ubicación';
        toast(message);
      }
    } finally {
      dom.btnLocate.disabled = false;
    }
  }

  function setUserLocation(lat, lng) {
    var icon = L.divIcon({
      className: 'user-marker-wrap',
      html: '<span class="user-marker"></span>',
      iconSize: [18, 18],
      iconAnchor: [9, 9]
    });
    if (userMarker) {
      userMarker.setLatLng([lat, lng]);
    } else {
      userMarker = L.marker([lat, lng], { icon: icon, interactive: false }).addTo(map);
    }
  }

  async function searchBusinessesHere() {
    if (!map) return;
    if (map.getZoom() < 15) {
      toast('Acercate al menos a zoom 15 para buscar comercios');
      return;
    }

    var originalText = dom.btnSearchHere.textContent;
    dom.btnSearchHere.disabled = true;
    dom.btnSearchHere.textContent = 'Buscando...';
    try {
      var bounds = map.getBounds();
      var cacheKey = overpassCacheKey(bounds);
      var cached = readOverpassCache(cacheKey);
      if (cached) {
        suggestions = cached.suggestions.slice();
      } else {
        var query = buildOverpassQuery(bounds);
        var data = await fetchOverpassJsonWithFallback(query);
        suggestions = parseOverpassElements(data && data.elements);
        writeOverpassCache(cacheKey, suggestions);
      }
      renderSuggestions();
      toast(suggestions.length === 0
        ? 'No se encontraron comercios sugeridos en esta zona'
        : suggestions.length + ' comercios sugeridos');
    } catch (error) {
      console.warn('Búsqueda Overpass falló', error);
      toast('No se pudieron buscar comercios: ' + overpassErrorReason(error));
    } finally {
      dom.btnSearchHere.disabled = false;
      dom.btnSearchHere.textContent = originalText;
    }
  }

  function clearSuggestions() {
    suggestions = [];
    if (suggestionLayer) suggestionLayer.clearLayers();
    updateClearSuggestionsButton();
    toast('Sugeridos quitados del mapa');
  }

  function updateClearSuggestionsButton() {
    if (!dom.btnClearSuggestions) return;
    dom.btnClearSuggestions.classList.toggle('hidden', suggestions.length === 0);
  }

  function overpassCacheKey(bounds) {
    return [
      bounds.getSouth(),
      bounds.getWest(),
      bounds.getNorth(),
      bounds.getEast()
    ].map(function (value) {
      return Number(value).toFixed(3);
    }).join(',');
  }

  function readOverpassCache(key) {
    var entry = overpassCache.get(key);
    if (!entry) return null;
    if (Date.now() - entry.createdAt >= OVERPASS_CACHE_TTL_MS) {
      overpassCache.delete(key);
      return null;
    }
    return entry;
  }

  function writeOverpassCache(key, items) {
    overpassCache.set(key, {
      createdAt: Date.now(),
      suggestions: items.slice()
    });
  }

  async function fetchOverpassJsonWithFallback(query) {
    var order = overpassEndpointOrder();
    var lastError = null;
    for (var i = 0; i < order.length; i += 1) {
      var endpointIndex = order[i];
      var endpoint = OVERPASS_ENDPOINTS[endpointIndex];
      try {
        var data = await fetchOverpassJson(endpoint, query);
        lastWorkingOverpassEndpoint = endpointIndex;
        return data;
      } catch (error) {
        lastError = error;
        console.warn('Overpass falló en ' + endpoint, error);
      }
    }
    throw lastError || new Error('No hay endpoints Overpass configurados');
  }

  function overpassEndpointOrder() {
    var order = [];
    if (typeof lastWorkingOverpassEndpoint === 'number' && OVERPASS_ENDPOINTS[lastWorkingOverpassEndpoint]) {
      order.push(lastWorkingOverpassEndpoint);
    }
    for (var i = 0; i < OVERPASS_ENDPOINTS.length; i += 1) {
      if (order.indexOf(i) === -1) order.push(i);
    }
    return order;
  }

  async function fetchOverpassJson(endpoint, query) {
    var controller = new AbortController();
    var timeout = setTimeout(function () { controller.abort(); }, 20000);
    try {
      var response;
      try {
        response = await fetch(endpoint, {
          method: 'POST',
          headers: { 'Content-Type': 'application/x-www-form-urlencoded; charset=utf-8' },
          body: 'data=' + encodeURIComponent(query),
          signal: controller.signal
        });
      } catch (error) {
        throw overpassNetworkError(error);
      }
      if (response.status !== 200) {
        throw new Error('HTTP ' + response.status);
      }
      var data;
      try {
        data = await response.json();
      } catch (error) {
        throw new Error('JSON inválido');
      }
      var responseError = overpassResponseError(data);
      if (responseError) {
        throw new Error(responseError);
      }
      return data;
    } catch (error) {
      if (error && error.name === 'AbortError') {
        throw new Error('Tiempo de espera agotado');
      }
      throw error;
    } finally {
      clearTimeout(timeout);
    }
  }

  function overpassNetworkError(error) {
    if (error && error.name === 'AbortError') {
      return new Error('Tiempo de espera agotado');
    }
    return new Error('Error de red o host inaccesible');
  }

  function overpassResponseError(data) {
    if (!data || typeof data !== 'object' || Array.isArray(data)) {
      return 'Respuesta JSON inválida';
    }
    if (data.error) {
      return overpassErrorValue(data.error);
    }
    if (typeof data.remark === 'string' && /runtime error/i.test(data.remark)) {
      return data.remark;
    }
    return null;
  }

  function overpassErrorValue(value) {
    if (typeof value === 'string') return value;
    try {
      return JSON.stringify(value);
    } catch (error) {
      return String(value);
    }
  }

  function overpassErrorReason(error) {
    if (!error) return 'motivo desconocido';
    if (error.name === 'AbortError') return 'Tiempo de espera agotado';
    return error.message || String(error);
  }

  function buildOverpassQuery(bounds) {
    var bbox = [
      bounds.getSouth().toFixed(6),
      bounds.getWest().toFixed(6),
      bounds.getNorth().toFixed(6),
      bounds.getEast().toFixed(6)
    ].join(',');
    var amenities = 'restaurant|cafe|bar|fast_food|pharmacy|pub|ice_cream|food_court';
    return '[out:json][timeout:20];\n' +
      '(\n' +
      '  node["shop"](' + bbox + ');\n' +
      '  way["shop"](' + bbox + ');\n' +
      '  node["amenity"~"^(' + amenities + ')$"](' + bbox + ');\n' +
      '  way["amenity"~"^(' + amenities + ')$"](' + bbox + ');\n' +
      '  node["office"](' + bbox + ');\n' +
      '  way["office"](' + bbox + ');\n' +
      ');\n' +
      'out center 300;';
  }

  function parseOverpassElements(elements) {
    if (!Array.isArray(elements)) return [];
    var seen = new Set();
    var savedOsmIds = new Set();
    prospects.forEach(function (prospect) {
      if (prospect.origen && prospect.origen.tipo === 'osm' && prospect.origen.osm_id) {
        savedOsmIds.add(prospect.origen.osm_id);
      }
    });

    var parsed = [];
    for (var i = 0; i < elements.length && parsed.length < 300; i += 1) {
      var element = elements[i];
      if (!element || !element.type || !element.id) continue;
      var lat = Number(element.lat);
      var lng = Number(element.lon);
      if (element.type === 'way' && element.center) {
        lat = Number(element.center.lat);
        lng = Number(element.center.lon);
      }
      if (!Number.isFinite(lat) || !Number.isFinite(lng)) continue;
      var osmId = element.type + '/' + element.id;
      if (seen.has(osmId) || savedOsmIds.has(osmId)) continue;
      seen.add(osmId);
      var tags = element.tags || {};
      parsed.push({
        osm_id: osmId,
        lat: lat,
        lng: lng,
        nombre: typeof tags.name === 'string' && tags.name.trim() ? tags.name.trim() : 'Comercio sin nombre',
        rubro: osmTypeLabel(tags),
        direccion: osmAddress(tags),
        rawType: tags.shop || tags.amenity || tags.office || ''
      });
    }
    return parsed;
  }

  function osmTypeLabel(tags) {
    if (tags.shop) return 'Tienda / ' + tags.shop;
    if (tags.amenity) {
      var names = {
        restaurant: 'Restaurante',
        cafe: 'Café',
        bar: 'Bar',
        fast_food: 'Comida rápida',
        pharmacy: 'Farmacia',
        pub: 'Pub',
        ice_cream: 'Heladería',
        food_court: 'Patio de comidas'
      };
      return names[tags.amenity] || tags.amenity;
    }
    if (tags.office) return 'Oficina / ' + tags.office;
    return 'Comercio';
  }

  function osmAddress(tags) {
    var street = [tags['addr:street'], tags['addr:housenumber']].filter(Boolean).join(' ');
    var city = tags['addr:city'] || '';
    return [street, city].filter(Boolean).join(', ');
  }

  function renderSuggestions() {
    if (!suggestionLayer) return;
    suggestionLayer.clearLayers();
    suggestions.forEach(function (suggestion, index) {
      var marker = L.circleMarker([suggestion.lat, suggestion.lng], {
        renderer: canvasRenderer,
        radius: 6,
        color: 'rgba(255, 255, 255, 0.8)',
        weight: 2,
        opacity: 0.9,
        fillColor: '#64748B',
        fillOpacity: 0.88,
        title: suggestion.nombre
      });
      marker.on('click', function () {
        openSuggestionSheet(index);
      });
      marker.addTo(suggestionLayer);
    });
    updateClearSuggestionsButton();
  }

  function openSuggestionSheet(index) {
    var suggestion = suggestions[index];
    if (!suggestion) return;
    openSheet(
      sheetHeader('Comercio sugerido', 'Todavía no está guardado') +
      '<div class="info-grid">' +
      '<div><strong>Nombre:</strong> ' + escapeHtml(suggestion.nombre) + '</div>' +
      '<div><strong>Tipo:</strong> ' + escapeHtml(suggestion.rubro) + '</div>' +
      '<div><strong>Dirección OSM:</strong> ' + escapeHtml(suggestion.direccion || 'Sin dirección cargada') + '</div>' +
      '</div>' +
      '<div class="sheet-actions single"><button id="addSuggestion" class="primary-action" type="button">Agregar como prospecto</button></div>'
    );
    document.getElementById('addSuggestion').addEventListener('click', function () {
      openProspectForm({
        lat: suggestion.lat,
        lng: suggestion.lng,
        nombre: suggestion.nombre === 'Comercio sin nombre' ? '' : suggestion.nombre,
        rubro: suggestion.rawType || suggestion.rubro,
        direccion: suggestion.direccion,
        origen: { tipo: 'osm', osm_id: suggestion.osm_id }
      });
    });
  }

  function openProspectForm(prefill) {
    var selectedState = validState(prefill.estado || 'pendiente');
    var lat = Number(prefill.lat);
    var lng = Number(prefill.lng);
    var body =
      sheetHeader('Nuevo comercio', 'Se agrega a la lista "' + activeListName() + '"') +
      '<div class="info-grid"><div><strong>Coordenadas:</strong> ' + lat.toFixed(6) + ', ' + lng.toFixed(6) + '</div></div>' +
      '<div class="form-grid">' +
      formInput('formNombre', 'Nombre *', prefill.nombre || '', 'text', 'Nombre del comercio') +
      formInput('formRubro', 'Rubro', prefill.rubro || '', 'text', 'Ej.: almacén, farmacia, restaurante') +
      formInput('formDireccion', 'Dirección', prefill.direccion || '', 'text', 'Calle y número') +
      formInput('formTelefono', 'Teléfono', prefill.telefono || '', 'tel', 'Teléfono') +
      formInput('formContacto', 'Contacto', prefill.contacto || '', 'text', 'Persona de contacto') +
      '</div>' +
      '<h2 class="section-title">Estado</h2>' +
      '<div class="state-selector">' + ESTADOS.map(function (estado) {
        return stateChoiceHtml(estado, estado.id === selectedState);
      }).join('') + '</div>' +
      '<div class="sheet-actions single"><button id="saveNewProspect" class="primary-action" type="button">Guardar prospecto</button></div>';

    openSheet(body);

    dom.bottomSheet.querySelectorAll('.state-choice').forEach(function (button) {
      button.addEventListener('click', function () {
        selectedState = validState(button.getAttribute('data-state'));
        dom.bottomSheet.querySelectorAll('.state-choice').forEach(function (item) {
          item.classList.toggle('active', item === button);
        });
      });
    });

    document.getElementById('saveNewProspect').addEventListener('click', async function (event) {
      var button = event.currentTarget;
      var nombre = valueOf('formNombre').trim();
      if (!nombre) {
        toast('El nombre es obligatorio');
        return;
      }
      button.disabled = true;
      try {
        var now = nowIso();
        var prospect = {
          id: newProspectId(),
          nombre: nombre,
          rubro: valueOf('formRubro').trim(),
          direccion: valueOf('formDireccion').trim(),
          telefono: valueOf('formTelefono').trim(),
          contacto: valueOf('formContacto').trim(),
          estado: selectedState,
          notas: [],
          historialEstados: [],
          fechaAlta: now,
          fechaUltimoCambio: now,
          lat: lat,
          lng: lng,
          list_id: activeListId,
          origen: prefill.origen || { tipo: 'manual' }
        };
        await persistProspect(prospect);
        renderAll();
        closeSheet();
        toast('Agregado a ' + activeListName());
      } catch (error) {
        console.error(error);
        toast('No se pudo guardar el prospecto');
        button.disabled = false;
      }
    });
  }

  function openProspectSheet(id) {
    var prospect = prospects.get(id);
    if (!prospect) {
      toast('El prospecto ya no existe');
      return;
    }
    renderProspectSheet(prospect);
  }

  function renderProspectSheet(prospect) {
    var estado = ESTADO_POR_ID[validState(prospect.estado)];
    var notes = Array.isArray(prospect.notas) ? prospect.notas : [];
    var history = Array.isArray(prospect.historialEstados) ? prospect.historialEstados : [];
    var directionsUrl = 'https://www.google.com/maps/dir/?api=1&destination=' +
      encodeURIComponent(prospect.lat + ',' + prospect.lng);

    var body =
      sheetHeader(prospect.nombre, stateLabel(prospect.estado) + ' · actualizado ' + formatDate(prospect.fechaUltimoCambio)) +
      '<div class="form-grid">' +
      formInput('editNombre', 'Nombre *', prospect.nombre, 'text', 'Nombre del comercio') +
      formInput('editRubro', 'Rubro', prospect.rubro, 'text', 'Rubro') +
      formInput('editDireccion', 'Dirección', prospect.direccion, 'text', 'Dirección') +
      formInput('editTelefono', 'Teléfono', prospect.telefono, 'tel', 'Teléfono') +
      formInput('editContacto', 'Contacto', prospect.contacto, 'text', 'Contacto') +
      '</div>' +
      '<div class="info-grid">' +
      '<div><strong>Estado actual:</strong> <span style="color:' + estado.color + '">' + escapeHtml(estado.label) + '</span></div>' +
      '<div><strong>Alta:</strong> ' + escapeHtml(formatDate(prospect.fechaAlta)) + '</div>' +
      '<div><strong>Lista:</strong> ' + escapeHtml(listName(prospect.list_id)) + '</div>' +
      '<div><strong>Origen:</strong> ' + escapeHtml(originLabel(prospect.origen)) + '</div>' +
      '</div>' +
      '<h2 class="section-title">Estado</h2>' +
      '<div class="state-selector">' + ESTADOS.map(function (item) {
        return stateChoiceHtml(item, item.id === validState(prospect.estado));
      }).join('') + '</div>' +
      '<h2 class="section-title">Notas</h2>' +
      '<div class="notes-list">' +
      (notes.length ? notes.map(noteHtml).join('') : '<div class="empty-state">Sin notas todavía</div>') +
      '</div>' +
      '<div class="note-form">' +
      '<textarea id="newNote" rows="2" placeholder="Agregar una nota con fecha y hora"></textarea>' +
      '<button id="addNote" class="secondary-action" type="button">Agregar</button>' +
      '</div>' +
      '<h2 class="section-title">Historial de estados</h2>' +
      '<div class="history-list">' +
      (history.length ? history.map(historyHtml).join('') : '<div class="empty-state">Sin cambios de estado</div>') +
      '</div>' +
      '<div class="sheet-actions">' +
      '<button id="saveProspect" class="primary-action" type="button">Guardar datos</button>' +
      '<a id="directionsProspect" class="secondary-action action-link" href="' + escapeHtml(directionsUrl) + '">Cómo llegar</a>' +
      '<button id="deleteProspect" class="danger-action" type="button">Borrar prospecto</button>' +
      '</div>';

    openSheet(body);
    bindProspectSheet(prospect);
  }

  function bindProspectSheet(prospect) {
    dom.bottomSheet.querySelectorAll('.state-choice').forEach(function (button) {
      button.addEventListener('click', async function () {
        var nextState = validState(button.getAttribute('data-state'));
        if (nextState === validState(prospect.estado)) return;
        try {
          collectProspectForm(prospect);
          var previousState = validState(prospect.estado);
          prospect.estado = nextState;
          prospect.historialEstados.push({
            fecha: nowIso(),
            anterior: previousState,
            nuevo: nextState
          });
          prospect.fechaUltimoCambio = nowIso();
          await persistProspect(prospect);
          renderAll();
          toast('Estado actualizado');
          renderProspectSheet(prospect);
        } catch (error) {
          console.error(error);
          toast('No se pudo actualizar el estado');
        }
      });
    });

    document.getElementById('saveProspect').addEventListener('click', async function (event) {
      var button = event.currentTarget;
      button.disabled = true;
      try {
        collectProspectForm(prospect);
        if (!prospect.nombre) {
          toast('El nombre es obligatorio');
          button.disabled = false;
          return;
        }
        prospect.fechaUltimoCambio = nowIso();
        await persistProspect(prospect);
        renderAll();
        toast('Datos guardados');
        renderProspectSheet(prospect);
      } catch (error) {
        console.error(error);
        toast('No se pudieron guardar los datos');
        button.disabled = false;
      }
    });

    document.getElementById('deleteProspect').addEventListener('click', async function () {
      var confirmed = window.confirm('¿Borrar "' + prospect.nombre + '"? Esta acción no se puede deshacer.');
      if (!confirmed) return;
      try {
        await deleteProspect(prospect.id);
        closeSheet();
        renderAll();
        toast('Prospecto borrado');
      } catch (error) {
        console.error(error);
        toast('No se pudo borrar el prospecto');
      }
    });

    document.getElementById('addNote').addEventListener('click', async function () {
      var input = document.getElementById('newNote');
      var text = input.value.trim();
      if (!text) {
        toast('Escribí una nota antes de agregarla');
        return;
      }
      try {
        prospect.notas.push({
          id: newProspectId('n'),
          texto: text,
          fecha: nowIso()
        });
        prospect.fechaUltimoCambio = nowIso();
        await persistProspect(prospect);
        renderAll();
        renderProspectSheet(prospect);
      } catch (error) {
        console.error(error);
        toast('No se pudo guardar la nota');
      }
    });

    dom.bottomSheet.querySelectorAll('[data-note-delete]').forEach(function (button) {
      button.addEventListener('click', async function () {
        var noteId = button.getAttribute('data-note-delete');
        try {
          prospect.notas = prospect.notas.filter(function (note) { return note.id !== noteId; });
          prospect.fechaUltimoCambio = nowIso();
          await persistProspect(prospect);
          renderAll();
          renderProspectSheet(prospect);
        } catch (error) {
          console.error(error);
          toast('No se pudo borrar la nota');
        }
      });
    });
  }

  function collectProspectForm(prospect) {
    prospect.nombre = valueOf('editNombre').trim();
    prospect.rubro = valueOf('editRubro').trim();
    prospect.direccion = valueOf('editDireccion').trim();
    prospect.telefono = valueOf('editTelefono').trim();
    prospect.contacto = valueOf('editContacto').trim();
  }

  function renderAll() {
    renderFilterBar();
    renderMarkers();
    renderListsBar();
    renderList();
  }

  function activeProspects() {
    return Array.from(prospects.values()).filter(function (prospect) {
      return prospect.list_id === activeListId;
    });
  }

  function renderFilterBar() {
    var counts = countByState();
    var total = activeProspects().length;
    var chips = ['<button class="chip-button' + (stateFilter === null ? ' active' : '') + '" type="button" data-state="">Todos · ' + total + '</button>'];
    ESTADOS.forEach(function (estado) {
      var active = stateFilter === estado.id;
      chips.push(
        '<button class="chip-button' + (active ? ' active' : '') + '" type="button" data-state="' + estado.id + '" style="color:' + estado.color + '">' +
        '<span class="state-dot" style="background:' + estado.color + '"></span>' +
        escapeHtml(estado.label) + ' · ' + (counts[estado.id] || 0) +
        '</button>'
      );
    });
    dom.filterBar.innerHTML = chips.join('');
    dom.filterBar.querySelectorAll('[data-state]').forEach(function (button) {
      button.addEventListener('click', function () {
        var selected = button.getAttribute('data-state') || null;
        stateFilter = stateFilter === selected ? null : selected;
        renderAll();
      });
    });
  }

  function renderMarkers() {
    if (!prospectLayer) return;
    prospectLayer.clearLayers();
    activeProspects().forEach(function (prospect) {
      if (stateFilter && prospect.estado !== stateFilter) return;
      var estado = ESTADO_POR_ID[validState(prospect.estado)];
      var marker = L.circleMarker([prospect.lat, prospect.lng], {
        renderer: canvasRenderer,
        radius: 9,
        color: 'rgba(255, 255, 255, 0.94)',
        weight: 3,
        opacity: 0.95,
        fillColor: estado.color,
        fillOpacity: 1,
        title: prospect.nombre
      });
      marker.on('click', function () {
        openProspectSheet(prospect.id);
      });
      marker.addTo(prospectLayer);
    });
  }

  function renderListsBar() {
    if (!dom.listsChips) return;
    dom.listsChips.innerHTML = lists.map(function (list) {
      var count = countByList(list.id);
      var active = list.id === activeListId;
      return '<button class="list-chip' + (active ? ' active' : '') + '" type="button" data-list="' + escapeHtml(list.id) + '">' +
        escapeHtml(list.nombre) + ' · ' + count +
        '</button>';
    }).join('');
    dom.listsChips.querySelectorAll('[data-list]').forEach(function (chip) {
      chip.addEventListener('click', async function () {
        var id = chip.getAttribute('data-list');
        if (id === activeListId) return;
        try {
          await activateList(id);
          toast('Lista activa: ' + listName(id));
        } catch (error) {
          console.error(error);
          toast('No se pudo activar la lista');
        }
      });
    });
  }

  async function activateList(id) {
    if (!findList(id)) throw new Error('Lista inexistente');
    activeListId = id;
    await kvSet(ACTIVE_LIST_KEY, activeListId);
    renderAll();
  }

  function openNewListSheet() {
    openSheet(
      sheetHeader('Nueva lista', 'La lista nueva queda activa') +
      '<div class="form-grid">' +
      formInput('newListName', 'Nombre *', '', 'text', 'Ej.: Zona norte') +
      '</div>' +
      '<div class="sheet-actions single"><button id="createList" class="primary-action" type="button">Crear lista</button></div>'
    );
    document.getElementById('createList').addEventListener('click', async function (event) {
      var button = event.currentTarget;
      var nombre = valueOf('newListName').trim();
      if (!nombre) {
        toast('El nombre es obligatorio');
        return;
      }
      button.disabled = true;
      try {
        var list = { id: newProspectId('l'), nombre: nombre, creada: nowIso() };
        lists.push(list);
        activeListId = list.id;
        await persistLists();
        closeSheet();
        renderAll();
        toast('Lista "' + nombre + '" creada y activada');
      } catch (error) {
        console.error(error);
        toast('No se pudo crear la lista');
        button.disabled = false;
      }
    });
  }

  function openManageListsSheet() {
    var rows = lists.map(function (list) {
      var count = countByList(list.id);
      var active = list.id === activeListId;
      return '<div class="list-manage-row">' +
        '<div class="list-manage-info"><strong>' + escapeHtml(list.nombre) + '</strong>' +
        '<small>' + count + (count === 1 ? ' prospecto' : ' prospectos') + (active ? ' · activa' : '') + '</small></div>' +
        '<button class="secondary-action list-manage-btn" type="button" data-rename="' + escapeHtml(list.id) + '">Renombrar</button>' +
        '<button class="danger-action list-manage-btn" type="button" data-delete-list="' + escapeHtml(list.id) + '">Borrar</button>' +
        '</div>';
    }).join('');
    openSheet(
      sheetHeader('Administrar listas', 'Renombrar o borrar listas de prospectos') +
      '<div class="list-manage">' + rows + '</div>'
    );

    dom.bottomSheet.querySelectorAll('[data-rename]').forEach(function (button) {
      button.addEventListener('click', function () {
        openRenameListSheet(button.getAttribute('data-rename'));
      });
    });
    dom.bottomSheet.querySelectorAll('[data-delete-list]').forEach(function (button) {
      button.addEventListener('click', async function () {
        var id = button.getAttribute('data-delete-list');
        var list = findList(id);
        if (!list) return;
        if (lists.length <= 1) {
          toast('No podés borrar la única lista');
          return;
        }
        var count = countByList(id);
        var confirmed = window.confirm(
          '¿Borrar la lista "' + list.nombre + '"? Se borrarán también sus ' + count +
          (count === 1 ? ' prospecto' : ' prospectos') + '. Esta acción no se puede deshacer.'
        );
        if (!confirmed) return;
        button.disabled = true;
        try {
          await deleteList(id);
          renderAll();
          toast('Lista "' + list.nombre + '" borrada');
          openManageListsSheet();
        } catch (error) {
          console.error(error);
          toast('No se pudo borrar la lista');
          button.disabled = false;
        }
      });
    });
  }

  function openRenameListSheet(id) {
    var list = findList(id);
    if (!list) return;
    openSheet(
      sheetHeader('Renombrar lista', escapeHtml(list.nombre)) +
      '<div class="form-grid">' +
      formInput('renameListName', 'Nombre *', list.nombre, 'text', 'Nombre de la lista') +
      '</div>' +
      '<div class="sheet-actions single"><button id="confirmRenameList" class="primary-action" type="button">Guardar nombre</button></div>'
    );
    document.getElementById('confirmRenameList').addEventListener('click', async function (event) {
      var button = event.currentTarget;
      var nombre = valueOf('renameListName').trim();
      if (!nombre) {
        toast('El nombre es obligatorio');
        return;
      }
      button.disabled = true;
      try {
        list.nombre = nombre;
        await persistLists();
        renderAll();
        toast('Lista renombrada');
        openManageListsSheet();
      } catch (error) {
        console.error(error);
        toast('No se pudo renombrar la lista');
        button.disabled = false;
      }
    });
  }

  async function deleteList(id) {
    var doomed = [];
    prospects.forEach(function (prospect) {
      if (prospect.list_id === id) doomed.push(prospect.id);
    });
    for (var i = 0; i < doomed.length; i += 1) {
      prospects.delete(doomed[i]);
      await kvDelete(PROSPECT_PREFIX + doomed[i]);
    }
    lists = lists.filter(function (list) { return list.id !== id; });
    if (activeListId === id) {
      activeListId = lists.length ? lists[0].id : null;
    }
    await persistLists();
    await saveIndex();
  }

  function renderList() {
    if (!dom.prospectList) return;
    var rows = filteredProspects();
    var total = activeProspects().length;
    dom.listSummary.textContent = total + (total === 1 ? ' comercio' : ' comercios') + ' en "' + activeListName() + '"';
    if (!rows.length) {
      dom.prospectList.innerHTML = '<div class="empty-state">No hay prospectos para este filtro</div>';
      return;
    }
    dom.prospectList.innerHTML = rows.map(function (prospect) {
      var estado = ESTADO_POR_ID[validState(prospect.estado)];
      return '<button class="prospect-row" type="button" data-id="' + escapeHtml(prospect.id) + '">' +
        '<span class="row-color" style="background:' + estado.color + '"></span>' +
        '<span><strong>' + escapeHtml(prospect.nombre) + '</strong>' +
        '<small>' + escapeHtml(prospect.rubro || 'Sin rubro') + '</small>' +
        '<small>' + escapeHtml(prospect.direccion || 'Sin dirección') + '</small></span>' +
        '<span class="item-meta">' + escapeHtml(formatDate(prospect.fechaUltimoCambio)) + '</span>' +
        '</button>';
    }).join('');
    dom.prospectList.querySelectorAll('[data-id]').forEach(function (row) {
      row.addEventListener('click', function () {
        var prospect = prospects.get(row.getAttribute('data-id'));
        if (!prospect) return;
        closeList();
        map.setView([prospect.lat, prospect.lng], Math.max(map.getZoom(), 17));
        openProspectSheet(prospect.id);
      });
    });
  }

  function filteredProspects() {
    var query = normalizeText(searchText);
    return activeProspects()
      .filter(function (prospect) {
        if (stateFilter && prospect.estado !== stateFilter) return false;
        if (!query) return true;
        var haystack = normalizeText([
          prospect.nombre,
          prospect.rubro,
          prospect.direccion,
          prospect.contacto,
          prospect.telefono
        ].join(' '));
        return haystack.indexOf(query) !== -1;
      })
      .sort(function (a, b) {
        return Date.parse(b.fechaUltimoCambio || 0) - Date.parse(a.fechaUltimoCambio || 0);
      });
  }

  function countByState() {
    var counts = {};
    activeProspects().forEach(function (prospect) {
      var estado = validState(prospect.estado);
      counts[estado] = (counts[estado] || 0) + 1;
    });
    return counts;
  }

  function countByList(listId) {
    var count = 0;
    prospects.forEach(function (prospect) {
      if (prospect.list_id === listId) count += 1;
    });
    return count;
  }

  function toggleList() {
    var willOpen = dom.listPanel.classList.contains('hidden');
    dom.listPanel.classList.toggle('hidden', !willOpen);
    dom.btnToggleList.setAttribute('aria-expanded', String(willOpen));
    if (willOpen) {
      renderListsBar();
      renderList();
    }
  }

  function closeList() {
    dom.listPanel.classList.add('hidden');
    dom.btnToggleList.setAttribute('aria-expanded', 'false');
  }

  function openExportSheet() {
    var total = activeProspects().length;
    openSheet(
      sheetHeader('Exportar e importar', 'Lista activa: "' + activeListName() + '" · ' + total + (total === 1 ? ' prospecto' : ' prospectos')) +
      '<div class="export-options">' +
      '<button id="exportCsv" class="secondary-action" type="button">Exportar CSV (Excel)</button>' +
      '<button id="exportJson" class="secondary-action" type="button">Exportar JSON (respaldo)</button>' +
      '<button id="importJson" class="secondary-action" type="button">Importar JSON</button>' +
      '</div>'
    );
    document.getElementById('exportCsv').addEventListener('click', exportCsv);
    document.getElementById('exportJson').addEventListener('click', exportJson);
    document.getElementById('importJson').addEventListener('click', openImportSheet);
  }

  function exportRows() {
    return activeProspects().sort(function (a, b) {
      return a.nombre.localeCompare(b.nombre, 'es');
    });
  }

  async function exportCsv() {
    var headers = ['nombre', 'rubro', 'dirección', 'teléfono', 'contacto', 'estado', 'lat', 'lng', 'última nota', 'fecha último cambio'];
    var lines = [headers.map(csvEscape).join(',')];
    exportRows().forEach(function (prospect) {
      var notes = Array.isArray(prospect.notas) ? prospect.notas : [];
      var lastNote = notes.length ? notes[notes.length - 1].texto : '';
      lines.push([
        prospect.nombre,
        prospect.rubro || '',
        prospect.direccion || '',
        prospect.telefono || '',
        prospect.contacto || '',
        stateLabel(prospect.estado),
        String(prospect.lat),
        String(prospect.lng),
        lastNote,
        formatDate(prospect.fechaUltimoCambio)
      ].map(csvEscape).join(','));
    });
    var csv = '\uFEFF' + lines.join('\r\n');
    await copyText(csv, 'CSV copiado al portapapeles', 'Copiá manualmente este CSV');
  }

  async function exportJson() {
    var list = findList(activeListId);
    var payload = {
      formato: 'mapa_comercios_backup',
      version: 1,
      exportadoEn: nowIso(),
      lista: {
        id: activeListId,
        nombre: list ? list.nombre : 'Sin nombre'
      },
      prospectos: exportRows()
    };
    var json = JSON.stringify(payload, null, 2);
    await copyText(json, 'JSON copiado al portapapeles', 'Copiá manualmente este JSON');
  }

  async function copyText(text, successMessage, fallbackTitle) {
    try {
      if (!navigator.clipboard || typeof navigator.clipboard.writeText !== 'function') {
        throw new Error('clipboard unavailable');
      }
      await navigator.clipboard.writeText(text);
      closeSheet();
      toast(successMessage);
    } catch (error) {
      openSheet(
        sheetHeader('Exportar prospectos', fallbackTitle) +
        '<textarea class="export-textarea" readonly>' + escapeHtml(text) + '</textarea>' +
        '<div class="sheet-actions single"><button id="selectExport" class="primary-action" type="button">Seleccionar texto</button></div>'
      );
      document.getElementById('selectExport').addEventListener('click', function () {
        var area = dom.bottomSheet.querySelector('.export-textarea');
        area.focus();
        area.select();
      });
    }
  }

  function openImportSheet() {
    openSheet(
      sheetHeader('Importar JSON', 'Pegá un respaldo exportado; se crea como lista nueva') +
      '<textarea id="importText" class="export-textarea" placeholder="Pegá aquí el JSON de respaldo"></textarea>' +
      '<div class="sheet-actions single"><button id="confirmImport" class="primary-action" type="button">Importar como lista nueva</button></div>'
    );
    document.getElementById('confirmImport').addEventListener('click', async function (event) {
      var button = event.currentTarget;
      var text = valueOf('importText').trim();
      if (!text) {
        toast('Pegá primero el JSON de respaldo');
        return;
      }
      button.disabled = true;
      try {
        var result = await importBackup(text);
        closeSheet();
        var message = 'Importados ' + result.imported + (result.imported === 1 ? ' prospecto' : ' prospectos') +
          ' en "' + result.listName + '"';
        if (result.skipped) {
          message += ' (' + result.skipped + ' omitidos por inválidos)';
        }
        toast(message, 4200);
      } catch (error) {
        console.error(error);
        toast(error && error.message ? error.message : 'No se pudo importar el respaldo');
        button.disabled = false;
      }
    });
  }

  async function importBackup(text) {
    var data;
    try {
      data = JSON.parse(text);
    } catch (error) {
      throw new Error('El texto no es un JSON válido');
    }
    var items = null;
    var baseName = '';
    if (Array.isArray(data)) {
      items = data;
    } else if (data && typeof data === 'object' && Array.isArray(data.prospectos)) {
      items = data.prospectos;
      if (data.lista && typeof data.lista.nombre === 'string' && data.lista.nombre.trim()) {
        baseName = data.lista.nombre.trim();
      }
    }
    if (!items) {
      throw new Error('El JSON no tiene la estructura de un respaldo');
    }

    var valid = [];
    var skipped = 0;
    items.forEach(function (item) {
      var prospect = normalizeProspect(item);
      if (prospect) {
        valid.push(prospect);
      } else {
        skipped += 1;
      }
    });
    if (!valid.length) {
      throw new Error('Ninguna entrada del respaldo es válida');
    }

    var listName = uniqueListName(baseName ? baseName + ' (importada)' : 'Importada');
    var list = { id: newProspectId('l'), nombre: listName, creada: nowIso() };
    lists.push(list);

    var now = nowIso();
    for (var i = 0; i < valid.length; i += 1) {
      var prospect = valid[i];
      prospect.id = newProspectId();
      prospect.list_id = list.id;
      prospect.fechaUltimoCambio = prospect.fechaUltimoCambio || now;
      prospects.set(prospect.id, prospect);
      await kvSet(PROSPECT_PREFIX + prospect.id, prospect);
    }
    activeListId = list.id;
    await persistLists();
    await saveIndex();
    renderAll();
    return { imported: valid.length, skipped: skipped, listName: listName };
  }

  function uniqueListName(base) {
    var taken = {};
    lists.forEach(function (list) {
      taken[normalizeText(list.nombre)] = true;
    });
    if (!taken[normalizeText(base)]) return base;
    for (var i = 2; i < 100; i += 1) {
      var candidate = base + ' ' + i;
      if (!taken[normalizeText(candidate)]) return candidate;
    }
    return base + ' ' + Date.now().toString(36);
  }

  function csvEscape(value) {
    var text = String(value == null ? '' : value);
    if (/[",\r\n]/.test(text)) {
      return '"' + text.replace(/"/g, '""') + '"';
    }
    return text;
  }

  async function loadData() {
    prospects.clear();
    lists = normalizeLists(await kvGet(LISTS_KEY));
    var storedActive = await kvGet(ACTIVE_LIST_KEY);
    activeListId = typeof storedActive === 'string' ? storedActive : null;

    var index = await kvGet(INDEX_KEY);
    var keys = [];
    if (index && Array.isArray(index.ids)) {
      keys = index.ids.filter(function (id) { return typeof id === 'string' && id; })
        .map(function (id) { return PROSPECT_PREFIX + id; });
    } else {
      var allKeys = await kvList();
      keys = allKeys.filter(function (key) { return key.indexOf(PROSPECT_PREFIX) === 0; });
    }

    for (var i = 0; i < keys.length; i += 1) {
      try {
        var raw = await kvGet(keys[i]);
        var prospect = normalizeProspect(raw);
        if (prospect) prospects.set(prospect.id, prospect);
      } catch (error) {
        console.warn('Prospecto inválido o ilegible', keys[i], error);
      }
    }

    await migrateLists();
    await saveIndex();
  }

  async function migrateLists() {
    var orphans = [];
    prospects.forEach(function (prospect) {
      if (!prospect.list_id || !findList(prospect.list_id)) {
        orphans.push(prospect);
      }
    });

    if (!lists.length) {
      lists.push({ id: newProspectId('l'), nombre: 'General', creada: nowIso() });
    }

    if (orphans.length) {
      var general = findListByName('General');
      if (!general) {
        general = { id: newProspectId('l'), nombre: 'General', creada: nowIso() };
        lists.push(general);
      }
      for (var i = 0; i < orphans.length; i += 1) {
        orphans[i].list_id = general.id;
        try {
          await kvSet(PROSPECT_PREFIX + orphans[i].id, orphans[i]);
        } catch (error) {
          console.warn('No se pudo migrar el prospecto', orphans[i].id, error);
        }
      }
    }

    if (!findList(activeListId)) {
      activeListId = lists[0].id;
    }
    await persistLists();
  }

  async function persistLists() {
    await kvSet(LISTS_KEY, lists);
    await kvSet(ACTIVE_LIST_KEY, activeListId);
  }

  function normalizeLists(raw) {
    if (!Array.isArray(raw)) return [];
    var result = [];
    raw.forEach(function (item) {
      if (!item || typeof item !== 'object') return;
      if (typeof item.id !== 'string' || !item.id) return;
      if (typeof item.nombre !== 'string' || !item.nombre.trim()) return;
      result.push({
        id: item.id,
        nombre: item.nombre,
        creada: typeof item.creada === 'string' ? item.creada : nowIso()
      });
    });
    return result;
  }

  function findList(id) {
    if (!id) return null;
    for (var i = 0; i < lists.length; i += 1) {
      if (lists[i].id === id) return lists[i];
    }
    return null;
  }

  function findListByName(nombre) {
    var wanted = normalizeText(nombre);
    for (var i = 0; i < lists.length; i += 1) {
      if (normalizeText(lists[i].nombre) === wanted) return lists[i];
    }
    return null;
  }

  function listName(id) {
    var list = findList(id);
    return list ? list.nombre : 'Sin lista';
  }

  function activeListName() {
    return listName(activeListId);
  }

  async function persistProspect(prospect) {
    if (!prospect.list_id) prospect.list_id = activeListId;
    prospects.set(prospect.id, prospect);
    await kvSet(PROSPECT_PREFIX + prospect.id, prospect);
    await saveIndex();
  }

  async function deleteProspect(id) {
    prospects.delete(id);
    await kvDelete(PROSPECT_PREFIX + id);
    await saveIndex();
  }

  async function saveIndex() {
    await kvSet(INDEX_KEY, {
      ids: Array.from(prospects.keys()),
      actualizadoEn: nowIso()
    });
  }

  function scheduleSaveView() {
    clearTimeout(saveViewTimer);
    saveViewTimer = setTimeout(async function () {
      if (!map) return;
      try {
        var center = map.getCenter();
        await kvSet(VIEW_KEY, {
          lat: roundCoordinate(center.lat),
          lng: roundCoordinate(center.lng),
          zoom: map.getZoom()
        });
      } catch (error) {
        console.warn('No se pudo guardar la vista', error);
      }
    }, 450);
  }

  async function kvGet(key) {
    if (!window.Hub || !window.Hub.kv) throw new Error('Hub KV no disponible');
    return window.Hub.kv.get(key);
  }

  async function kvSet(key, value) {
    if (!window.Hub || !window.Hub.kv) throw new Error('Hub KV no disponible');
    return window.Hub.kv.set(key, value);
  }

  async function kvDelete(key) {
    if (!window.Hub || !window.Hub.kv) throw new Error('Hub KV no disponible');
    return window.Hub.kv.delete(key);
  }

  async function kvList() {
    if (!window.Hub || !window.Hub.kv) throw new Error('Hub KV no disponible');
    var keys = await window.Hub.kv.list();
    return Array.isArray(keys) ? keys : [];
  }

  function normalizeProspect(raw) {
    if (!raw || typeof raw !== 'object') return null;
    var lat = Number(raw.lat);
    var lng = Number(raw.lng);
    if (typeof raw.id !== 'string' || !raw.id) return null;
    if (typeof raw.nombre !== 'string' || !raw.nombre.trim()) return null;
    if (!Number.isFinite(lat) || !Number.isFinite(lng)) return null;
    return {
      id: raw.id,
      nombre: raw.nombre,
      rubro: typeof raw.rubro === 'string' ? raw.rubro : '',
      direccion: typeof raw.direccion === 'string' ? raw.direccion : '',
      telefono: typeof raw.telefono === 'string' ? raw.telefono : '',
      contacto: typeof raw.contacto === 'string' ? raw.contacto : '',
      estado: validState(raw.estado),
      notas: Array.isArray(raw.notas) ? raw.notas.filter(function (note) {
        return note && typeof note.id === 'string' && typeof note.texto === 'string' && typeof note.fecha === 'string';
      }) : [],
      historialEstados: Array.isArray(raw.historialEstados) ? raw.historialEstados.filter(function (item) {
        return item && typeof item.fecha === 'string' && typeof item.nuevo === 'string';
      }) : [],
      fechaAlta: typeof raw.fechaAlta === 'string' ? raw.fechaAlta : nowIso(),
      fechaUltimoCambio: typeof raw.fechaUltimoCambio === 'string' ? raw.fechaUltimoCambio : nowIso(),
      lat: lat,
      lng: lng,
      list_id: typeof raw.list_id === 'string' && raw.list_id ? raw.list_id : null,
      origen: raw.origen && typeof raw.origen === 'object' ? raw.origen : { tipo: 'manual' }
    };
  }

  function normalizeView(raw) {
    if (!raw || typeof raw !== 'object') return null;
    var lat = Number(raw.lat);
    var lng = Number(raw.lng);
    var zoom = Number(raw.zoom);
    if (!Number.isFinite(lat) || !Number.isFinite(lng) || !Number.isFinite(zoom)) return null;
    return {
      lat: lat,
      lng: lng,
      zoom: Math.max(3, Math.min(19, zoom))
    };
  }

  function validState(value) {
    return ESTADO_POR_ID[value] ? value : 'pendiente';
  }

  function stateLabel(value) {
    return ESTADO_POR_ID[validState(value)].label;
  }

  function originLabel(origin) {
    if (origin && origin.tipo === 'osm') {
      return 'OpenStreetMap (' + (origin.osm_id || 'sin id') + ')';
    }
    return 'Carga manual';
  }

  function stateChoiceHtml(estado, active) {
    return '<button class="state-choice' + (active ? ' active' : '') + '" type="button" data-state="' + estado.id + '" style="color:' + estado.color + '">' +
      '<span class="state-dot" style="background:' + estado.color + '"></span>' + escapeHtml(estado.label) +
      '</button>';
  }

  function noteHtml(note) {
    return '<div class="note-item">' +
      '<div><span class="note-date">' + escapeHtml(formatDate(note.fecha)) + '</span>' +
      '<div class="note-text">' + escapeHtml(note.texto) + '</div></div>' +
      '<button class="note-delete" type="button" data-note-delete="' + escapeHtml(note.id) + '" aria-label="Borrar nota">×</button>' +
      '</div>';
  }

  function historyHtml(item) {
    var previous = item.anterior ? stateLabel(item.anterior) : 'Sin estado';
    var next = stateLabel(item.nuevo);
    return '<div class="history-item">' +
      '<span class="history-date">' + escapeHtml(formatDate(item.fecha)) + '</span>' +
      escapeHtml(previous) + ' → ' + escapeHtml(next) +
      '</div>';
  }

  function formInput(id, label, value, type, placeholder) {
    return '<label for="' + id + '">' + escapeHtml(label) +
      '<input id="' + id + '" type="' + type + '" value="' + escapeHtml(value || '') + '" placeholder="' + escapeHtml(placeholder || '') + '">' +
      '</label>';
  }

  function sheetHeader(title, subtitle) {
    return '<div class="sheet-header">' +
      '<div><h2 class="sheet-title">' + escapeHtml(title) + '</h2>' +
      '<p class="sheet-subtitle">' + escapeHtml(subtitle || '') + '</p></div>' +
      '<button class="sheet-close" type="button" aria-label="Cerrar">×</button>' +
      '</div>';
  }

  function openSheet(contentHtml) {
    dom.bottomSheet.innerHTML = '<div class="sheet-handle"></div>' + contentHtml;
    dom.bottomSheet.classList.remove('hidden');
    dom.sheetBackdrop.classList.remove('hidden');
    var closeButton = dom.bottomSheet.querySelector('.sheet-close');
    if (closeButton) closeButton.addEventListener('click', closeSheet);
  }

  function closeSheet() {
    dom.bottomSheet.classList.add('hidden');
    dom.sheetBackdrop.classList.add('hidden');
    dom.bottomSheet.innerHTML = '';
  }

  function toast(message, duration) {
    clearTimeout(toastTimer);
    dom.toast.textContent = message;
    dom.toast.classList.remove('hidden');
    toastTimer = setTimeout(function () {
      dom.toast.classList.add('hidden');
    }, duration || 3400);
  }

  function valueOf(id) {
    var element = document.getElementById(id);
    return element ? element.value : '';
  }

  function newProspectId(prefix) {
    return (prefix || 'c') + Date.now().toString(36) + Math.random().toString(36).slice(2, 8);
  }

  function nowIso() {
    return new Date().toISOString();
  }

  function roundCoordinate(value) {
    return Math.round(Number(value) * 1000000) / 1000000;
  }

  function formatDate(iso) {
    var date = new Date(iso);
    if (Number.isNaN(date.getTime())) return 'sin fecha';
    var pad = function (number) { return String(number).padStart(2, '0'); };
    return pad(date.getDate()) + '/' + pad(date.getMonth() + 1) + '/' + date.getFullYear() +
      ' ' + pad(date.getHours()) + ':' + pad(date.getMinutes());
  }

  function normalizeText(value) {
    return String(value || '')
      .toLowerCase()
      .normalize('NFD')
      .replace(/[\u0300-\u036f]/g, '');
  }

  function escapeHtml(value) {
    return String(value == null ? '' : value).replace(/[&<>"']/g, function (char) {
      return {
        '&': '&amp;',
        '<': '&lt;',
        '>': '&gt;',
        '"': '&quot;',
        "'": '&#39;'
      }[char];
    });
  }
})();
