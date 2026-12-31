const invoke = window.__TAURI__?.core?.invoke;
const listen = window.__TAURI__?.event?.listen;
const $ = id => document.getElementById(id);
let latest = null;
let locked = false;
let lastPreview = "";

const formatBytes = value => {
  if (value === null || value === undefined) return "—";
  const gb = value / 1073741824;
  return gb >= 1 ? gb.toFixed(1) + " ГБ" : (value / 1048576).toFixed(0) + " МБ";
};

async function call(name, args = {}) {
  if (!invoke) return null;
  return invoke(name, args);
}

async function loadPair() {
  try {
    const pair = await call("get_pair_info");
    if (!pair || !pair.port) return;
    $("qrFrame").innerHTML = pair.qr_svg;
    $("ipAddress").textContent = pair.ip;
    $("portValue").textContent = pair.port;
    $("tokenValue").textContent = pair.token;
    $("copyButton").onclick = async () => {
      await navigator.clipboard.writeText(pair.payload);
      $("copyButton").textContent = "Скопировано";
      setTimeout(() => $("copyButton").textContent = "Копировать данные", 1500);
    };
  } catch (error) {
    $("ipAddress").textContent = "Не удалось определить";
    $("recordHint").textContent = String(error);
  }
}

function setQuality(value) {
  document.querySelectorAll("[data-quality]").forEach(button => {
    button.classList.toggle("selected", button.dataset.quality === value);
  });
}

async function refreshPreview() {
  if (!latest?.online) {
    lastPreview = "";
    $("previewImage").removeAttribute("src");
    $("previewHint").textContent = "Телефон не в сети";
    return;
  }
  try {
    const data = await call("get_preview");
    if (data) {
      const source = "data:image/jpeg;base64," + data;
      if (source !== lastPreview) {
        $("previewImage").src = source;
        lastPreview = source;
      }
      $("previewHint").textContent = "";
      $("previewImage").style.opacity = "1";
    } else {
      $("previewHint").textContent = lastPreview ? "Нет свежего кадра с телефона" : "Ожидание первого кадра с телефона…";
      $("previewImage").style.opacity = lastPreview ? "0.45" : "1";
    }
  } catch (error) {
    $("previewHint").textContent = "Предпросмотр временно недоступен";
  }
}

async function refresh() {
  try {
    const snapshot = await call("get_snapshot");
    if (!snapshot) {
      $("recordHint").textContent = "Откройте приложение WEBsafe для управления камерой.";
      return;
    }
    latest = snapshot;
    const online = snapshot.online;
    const paired = snapshot.paired;
    const pill = $("connectionPill");
    pill.classList.toggle("online", online);
    pill.querySelector("b").textContent = online ? "Телефон онлайн" : paired ? "Телефон офлайн" : "Ожидание телефона";
    $("deviceState").textContent = online ? "ОНЛАЙН" : paired ? "ОФЛАЙН" : "ОЖИДАНИЕ";
    $("deviceState").classList.toggle("online", online);
    $("deviceEmpty").hidden = online;
    $("livePreview").hidden = !online;
    $("deviceData").hidden = !paired;
    $("deviceEmptyTitle").textContent = paired ? "Телефон офлайн" : "Телефон ещё не подключён";
    $("deviceEmptyText").textContent = paired ? "Проверьте подключение телефона к Wi-Fi." : "Статус и параметры появятся после авторизации.";
    $("deviceName").textContent = snapshot.device_name || "Android";
    $("batteryValue").textContent = snapshot.battery === null ? "—" : snapshot.battery + "%";
    $("temperatureValue").textContent = snapshot.temperature === null ? "—" : snapshot.temperature.toFixed(1) + " °C";
    $("freeSpaceValue").textContent = formatBytes(snapshot.free_bytes);
    $("phoneQuality").textContent = snapshot.phone_quality || "—";
    $("recordButton").disabled = !online || locked;
    document.querySelectorAll("[data-quality]").forEach(button => button.disabled = !online || locked);
    $("recordButton").classList.toggle("active", snapshot.desired_recording);
    $("recordButton").textContent = snapshot.desired_recording ? "Остановить запись" : "Начать запись";
    $("recordHint").textContent = !paired ? "Подключите телефон, чтобы разблокировать управление." : !online ? "Нет связи с телефоном. Команды временно заблокированы." : snapshot.phone_recording ? "Запись выполняется на телефоне." : "Телефон готов к записи.";
    setQuality(snapshot.quality);
    renderRecords(snapshot.records || []);
    if (document.activeElement !== $("segmentMinutes")) $("segmentMinutes").value = String(snapshot.segment_minutes);
    if (document.activeElement !== $("retentionDays")) $("retentionDays").value = String(snapshot.retention_days);
    if (document.activeElement !== $("maxGb")) $("maxGb").value = Number(snapshot.max_gb).toFixed(1);
    $("maxGb").max = snapshot.max_archive_gb === null ? "0" : Number(snapshot.max_archive_gb).toFixed(1);
    $("diskFreeValue").textContent = formatBytes(snapshot.disk_free_bytes);
    $("diskMaxValue").textContent = snapshot.max_archive_gb === null ? "Не удалось определить" : Number(snapshot.max_archive_gb).toFixed(1) + " ГБ";
    $("networkWarning").hidden = snapshot.server_ready;
    await refreshPreview();
  } catch (error) {
    $("recordHint").textContent = "Ошибка связи с локальным сервером: " + error;
  }
}

function escapeHtml(value) {
  return String(value).replace(/[&<>"']/g, char => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[char]));
}

function renderRecords(records) {
  const list = $("recordList");
  if (!records.length) {
    list.innerHTML = '<div class="empty-row">Здесь появятся принятые видеофайлы.</div>';
    return;
  }
  list.innerHTML = records.map(record => {
    const name = escapeHtml(record.name);
    return '<div class="record-row"><span class="record-name">' + name + '</span><span class="record-date">' + escapeHtml(record.date) + '</span><span class="record-size">' + formatBytes(record.bytes) + '</span><button data-open="' + name + '">Открыть</button><button class="delete" data-delete="' + name + '">Удалить</button></div>';
  }).join("");
  list.querySelectorAll("[data-open]").forEach(button => button.addEventListener("click", () => call("open_recording", {fileName:button.dataset.open})));
  list.querySelectorAll("[data-delete]").forEach(button => button.addEventListener("click", async () => {
    const name = button.dataset.delete;
    if (!confirm("Удалить запись «" + name + "» с диска?")) return;
    button.disabled = true;
    try {
      await call("delete_recording", {fileName:name});
      await refresh();
    } catch (error) {
      button.disabled = false;
      alert("Не удалось удалить файл: " + error);
    }
  }));
}

document.querySelectorAll("[data-quality]").forEach(button => {
  button.addEventListener("click", async () => {
    if (!latest?.online || locked) return;
    const quality = button.dataset.quality;
    locked = true;
    setQuality(quality);
    try {
      await call("set_quality", {quality});
    } catch (error) {
      $("recordHint").textContent = String(error);
    }
    locked = false;
    refresh();
  });
});

$("recordButton").addEventListener("click", async () => {
  if (!latest?.online || locked) return;
  locked = true;
  try {
    await call("set_recording", {enabled:!latest.desired_recording});
  } catch (error) {
    $("recordHint").textContent = String(error);
  }
  locked = false;
  refresh();
});

$("saveSettings").addEventListener("click", async () => {
  const segmentMinutes = Number($("segmentMinutes").value);
  const retentionDays = Number($("retentionDays").value);
  const maxGb = Number($("maxGb").value);
  if (!Number.isFinite(maxGb) || maxGb < 0) {
    $("settingsStatus").textContent = "Укажите корректный лимит";
    return;
  }
  try {
    const limited = await call("set_settings", {segmentMinutes, retentionDays, maxGb});
    $("maxGb").value = Number(limited).toFixed(1);
    $("settingsStatus").textContent = limited < maxGb ? "Лимит ограничен свободным местом" : "Настройки сохранены";
    refresh();
  } catch (error) {
    $("settingsStatus").textContent = String(error);
  }
});

$("openRecords").addEventListener("click", () => call("open_records"));
loadPair();
refresh();
setInterval(refresh, 1500);
if (listen) listen("websafe-ready", async () => { await loadPair(); refresh(); });
