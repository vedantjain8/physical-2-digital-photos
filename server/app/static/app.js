(() => {
  const TOKEN_KEY = "photo_digitizer_api_token";
  let currentStatus = "all";
  let currentDevice = "";
  let currentSearch = "";
  let pollTimer = null;
  let activeItem = null;
  let editorView = "raw";
  let editQuad = null; // 4 normalized [x, y] points
  let editRotation = null; // null = auto, or 0/90/180/270
  let rawImageObj = null;
  let dragIdx = -1;
  const thumbCache = new Map();

  const $ = (id) => document.getElementById(id);

  function getToken() {
    return localStorage.getItem(TOKEN_KEY) || "";
  }

  function authHeaders() {
    const t = getToken();
    return t ? { Authorization: `Bearer ${t}` } : {};
  }

  async function apiFetch(url, options = {}) {
    const res = await fetch(url, {
      ...options,
      headers: { ...authHeaders(), ...(options.headers || {}) },
    });
    if (res.status === 401) {
      $("tokenModal").classList.remove("hidden");
      setConnBadge("Auth needed", "badge-warn");
      throw new Error("Unauthorized");
    }
    if (!res.ok) {
      const txt = await res.text();
      throw new Error(`HTTP ${res.status}: ${txt}`);
    }
    return res;
  }

  function setConnBadge(text, cls) {
    const el = $("connBadge");
    el.textContent = text;
    el.className = `badge ${cls}`;
  }

  function statusBadgeClass(st) {
    if (st === "uploaded") return "badge-ok";
    if (st === "needs_review") return "badge-warn";
    if (st === "failed") return "badge-err";
    return "badge-info";
  }

  function fmtTime(iso) {
    if (!iso) return "-";
    try { return new Date(iso).toLocaleTimeString(); } catch { return iso; }
  }

  async function loadImageBlobUrl(captureId, kind, versionKey) {
    const cacheKey = `${captureId}:${kind}:${versionKey}`;
    if (thumbCache.has(cacheKey)) return thumbCache.get(cacheKey);
    const res = await apiFetch(`/api/v1/captures/${captureId}/image/${kind}`);
    const url = URL.createObjectURL(await res.blob());
    thumbCache.set(cacheKey, url);
    if (thumbCache.size > 400) {
      const oldest = thumbCache.keys().next().value;
      URL.revokeObjectURL(thumbCache.get(oldest));
      thumbCache.delete(oldest);
    }
    return url;
  }

  async function refreshStats() {
    const res = await apiFetch("/api/v1/ui/stats");
    const data = await res.json();
    const c = data.counts;
    setConnBadge("Live", "badge-ok");

    $("statTotal").textContent = c.total_scans;
    $("statRate").textContent = `${data.throughput_per_min}/m`;
    $("statActive").textContent = c.queued + c.processing + c.processed + c.uploading;
    $("statReview").textContent = c.needs_review_count;
    $("statUploaded").textContent = c.uploaded;
    $("statFailed").textContent = c.failed;
    $("statWorkers").textContent = `${data.active_workers}/${data.worker_concurrency}`;
    $("statImmich").textContent = data.immich_configured ? "Ready" : "Off";

    // Connected devices table
    const dList = $("devicesList");
    const sel = $("deviceFilter");
    const prevSel = sel.value;
    sel.innerHTML = `<option value="">All phones</option>`;
    for (const d of data.devices) {
      const opt = document.createElement("option");
      opt.value = d.device_id;
      opt.textContent = `${d.device_name} (${d.photos})`;
      sel.appendChild(opt);
    }
    sel.value = prevSel;

    if (!data.devices.length) {
      dList.innerHTML = `<p class="muted">No phones connected yet.</p>`;
    } else {
      dList.innerHTML = `<table><thead><tr><th>Phone</th><th>Scans</th><th>Pend</th><th>Rev</th><th>Fail</th><th>Last Seen</th></tr></thead><tbody>${
        data.devices.map((d) => `<tr><td>${escapeHtml(d.device_name)}</td><td>${d.photos}</td><td>${d.pending}</td><td>${d.needs_review}</td><td>${d.failed}</td><td>${fmtTime(d.last_seen)}</td></tr>`).join("")
      }</tbody></table>`;
    }

    // Recent errors table
    const eList = $("errorsList");
    if (!data.recent_errors.length) {
      eList.innerHTML = `<p class="muted">No errors.</p>`;
    } else {
      eList.innerHTML = `<table><thead><tr><th>Scan</th><th>Phone</th><th>Error</th><th>Time</th></tr></thead><tbody>${
        data.recent_errors.map((e) => `<tr><td>${e.scan_number ? `#${String(e.scan_number).padStart(4, "0")}` : "-"}</td><td>${escapeHtml(e.device_name)}</td><td>${escapeHtml(e.error)}</td><td>${fmtTime(e.updated_at)}</td></tr>`).join("")
      }</tbody></table>`;
    }
  }

  async function refreshGallery() {
    const params = new URLSearchParams({ limit: "120" });
    if (currentStatus !== "all") params.set("status", currentStatus);
    if (currentSearch.trim()) params.set("search", currentSearch.trim());
    if (currentDevice) params.set("device_id", currentDevice);

    const res = await apiFetch(`/api/v1/captures?${params.toString()}`);
    const data = await res.json();
    const gallery = $("gallery");
    gallery.innerHTML = "";

    if (!data.items.length) {
      gallery.innerHTML = `<p class="muted">No matching scans.</p>`;
      return;
    }

    for (const item of data.items) {
      const card = document.createElement("article");
      card.className = "card";
      const label = escapeHtml(item.scan_label || "#----");
      const safeStatus = escapeHtml(item.status);
      const rot = item.rotation_deg ? `${Number(item.rotation_deg) || 0}°` : "";
      card.innerHTML = `
        <div class="card-img-wrap">
          <img alt="${label}" loading="lazy" />
          <span class="scan-pill">${label}</span>
          ${item.duplicate_warning ? `<span class="dup-pill">REPEAT?</span>` : ""}
        </div>
        <div class="card-body">
          <div class="card-row">
            <span class="badge ${statusBadgeClass(item.status)}">${safeStatus}</span>
            <span class="muted">${rot}</span>
          </div>
          <div class="card-row">
            <span class="muted">${escapeHtml(item.device_name)}</span>
            <span class="muted">${item.crop_confidence != null ? `crop ${(Number(item.crop_confidence) * 100).toFixed(0)}%` : ""}</span>
          </div>
          ${item.review_reason ? `<div class="muted">${escapeHtml(item.review_reason)}</div>` : ""}
        </div>
      `;
      card.addEventListener("click", () => openEditor(item));
      gallery.appendChild(card);

      const imgEl = card.querySelector("img");
      loadImageBlobUrl(item.capture_id, "thumb", item.updated_at)
        .then((u) => { imgEl.src = u; })
        .catch(() => {});
    }
  }

  async function refreshAll() {
    try {
      await Promise.all([refreshStats(), refreshGallery()]);
    } catch {
      if (getToken()) setConnBadge("Offline", "badge-err");
    }
  }

  function escapeHtml(s) {
    return String(s || "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  }

  // --- Interactive Crop & Rotate Modal ---
  async function openEditor(item) {
    activeItem = item;
    editQuad = cloneQuad(item.manual_quad || item.detected_quad || defaultQuad());
    editRotation = item.manual_rotation_deg;
    editorView = "raw";

    $("modalTitle").textContent = `Scan ${item.scan_label || "#----"}`;
    $("modalSubtitle").textContent = `${item.device_name} · ${item.status} · ${fmtTime(item.captured_at)}`;
    $("keepBorderToggle").checked = item.keep_white_border_override != null ? item.keep_white_border_override : false;
    updateRotationLabel();
    renderMeta(item);
    $("editorModal").classList.remove("hidden");
    switchEditorView("raw");

    const rawUrl = await loadImageBlobUrl(item.capture_id, "raw", item.sha256);
    const img = new Image();
    img.onload = () => {
      rawImageObj = img;
      drawCropCanvas();
    };
    img.src = rawUrl;

    const procUrl = await loadImageBlobUrl(item.capture_id, "processed", item.updated_at);
    $("processedImg").src = procUrl;
  }

  function defaultQuad() {
    return [[0.08, 0.08], [0.92, 0.08], [0.92, 0.92], [0.08, 0.92]];
  }

  function cloneQuad(q) {
    return q.map((p) => [p[0], p[1]]);
  }

  function updateRotationLabel() {
    const label = editRotation == null
      ? `Auto (${activeItem?.rotation_deg || 0}° via ${activeItem?.orientation_method || "none"})`
      : `Manual ${editRotation}°`;
    $("rotStatus").textContent = `Rotation: ${label}`;
  }

  function renderMeta(item) {
    const box = $("metaBox");
    box.textContent = "";
    const lines = [
      `capture: ${item.capture_id}`,
      `media:   ${item.media_id}`,
      `session: ${item.session_id}`,
      `sha256:  ${String(item.sha256 || "").slice(0, 16)}…`,
      `sharp:   ${item.sharpness_score != null ? Number(item.sharpness_score).toFixed(1) : "-"}`,
      `border:  ${item.white_border_trimmed ? "trimmed" : "kept"}`,
      `immich:  ${item.immich_asset_id || "-"}`,
      item.error ? `error:   ${item.error}` : "",
    ].filter(Boolean);
    lines.forEach((line, i) => {
      box.appendChild(document.createTextNode(line));
      if (i < lines.length - 1) box.appendChild(document.createElement("br"));
    });
  }

  function switchEditorView(view) {
    editorView = view;
    $("viewRawBtn").classList.toggle("active", view === "raw");
    $("viewProcBtn").classList.toggle("active", view === "processed");
    $("cropCanvas").classList.toggle("hidden", view !== "raw");
    $("processedImg").classList.toggle("hidden", view !== "processed");
    if (view === "raw") drawCropCanvas();
  }

  function drawCropCanvas() {
    const canvas = $("cropCanvas");
    if (!rawImageObj) return;
    const maxW = 760;
    const maxH = 520;
    const scale = Math.min(maxW / rawImageObj.width, maxH / rawImageObj.height, 1);
    canvas.width = Math.round(rawImageObj.width * scale);
    canvas.height = Math.round(rawImageObj.height * scale);

    const ctx = canvas.getContext("2d");
    ctx.drawImage(rawImageObj, 0, 0, canvas.width, canvas.height);

    if (editQuad && editQuad.length === 4) {
      ctx.strokeStyle = "#facc15";
      ctx.lineWidth = 3;
      ctx.beginPath();
      editQuad.forEach(([x, y], i) => {
        const px = x * canvas.width;
        const py = y * canvas.height;
        if (i === 0) ctx.moveTo(px, py); else ctx.lineTo(px, py);
      });
      ctx.closePath();
      ctx.stroke();

      editQuad.forEach(([x, y], i) => {
        const px = x * canvas.width;
        const py = y * canvas.height;
        ctx.fillStyle = i === dragIdx ? "#22c55e" : "#facc15";
        ctx.beginPath();
        ctx.arc(px, py, 9, 0, Math.PI * 2);
        ctx.fill();
        ctx.strokeStyle = "#111";
        ctx.lineWidth = 2;
        ctx.stroke();
      });
    }
  }

  function canvasCoords(evt) {
    const canvas = $("cropCanvas");
    const rect = canvas.getBoundingClientRect();
    const x = Math.max(0, Math.min(1, (evt.clientX - rect.left) / rect.width));
    const y = Math.max(0, Math.min(1, (evt.clientY - rect.top) / rect.height));
    return [x, y];
  }

  const canvas = $("cropCanvas");
  canvas.addEventListener("pointerdown", (e) => {
    if (!editQuad) return;
    const [x, y] = canvasCoords(e);
    let best = -1;
    let bestDist = 0.05;
    editQuad.forEach(([qx, qy], i) => {
      const d = Math.hypot(x - qx, y - qy);
      if (d < bestDist) { bestDist = d; best = i; }
    });
    if (best >= 0) {
      dragIdx = best;
      canvas.setPointerCapture(e.pointerId);
      drawCropCanvas();
    }
  });
  canvas.addEventListener("pointermove", (e) => {
    if (dragIdx < 0 || !editQuad) return;
    editQuad[dragIdx] = canvasCoords(e);
    drawCropCanvas();
  });
  canvas.addEventListener("pointerup", () => {
    dragIdx = -1;
    drawCropCanvas();
  });

  $("rotLeftBtn").addEventListener("click", () => {
    const base = editRotation == null ? (activeItem?.rotation_deg || 0) : editRotation;
    editRotation = (base + 270) % 360;
    updateRotationLabel();
  });
  $("rotRightBtn").addEventListener("click", () => {
    const base = editRotation == null ? (activeItem?.rotation_deg || 0) : editRotation;
    editRotation = (base + 90) % 360;
    updateRotationLabel();
  });
  $("rot180Btn").addEventListener("click", () => {
    const base = editRotation == null ? (activeItem?.rotation_deg || 0) : editRotation;
    editRotation = (base + 180) % 360;
    updateRotationLabel();
  });
  $("rotAutoBtn").addEventListener("click", () => {
    editRotation = null;
    updateRotationLabel();
  });
  $("resetQuadBtn").addEventListener("click", () => {
    editQuad = cloneQuad(activeItem?.detected_quad || defaultQuad());
    drawCropCanvas();
  });
  $("viewRawBtn").addEventListener("click", () => switchEditorView("raw"));
  $("viewProcBtn").addEventListener("click", () => switchEditorView("processed"));
  $("closeModalBtn").addEventListener("click", () => $("editorModal").classList.add("hidden"));

  $("saveReprocessBtn").addEventListener("click", async () => {
    if (!activeItem) return;
    await apiFetch(`/api/v1/captures/${activeItem.capture_id}/reprocess`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        manual_quad: editQuad,
        manual_rotation_deg: editRotation,
        keep_white_border: $("keepBorderToggle").checked,
        clear_review: true,
        force_reupload: true,
      }),
    });
    $("editorModal").classList.add("hidden");
    refreshAll();
  });

  $("approveBtn").addEventListener("click", async () => {
    if (!activeItem) return;
    await apiFetch(`/api/v1/captures/${activeItem.capture_id}/retry-upload`, { method: "POST" });
    $("editorModal").classList.add("hidden");
    refreshAll();
  });
  $("retryUploadBtn").addEventListener("click", async () => {
    if (!activeItem) return;
    await apiFetch(`/api/v1/captures/${activeItem.capture_id}/retry-upload`, { method: "POST" });
    $("editorModal").classList.add("hidden");
    refreshAll();
  });

  // Filters & controls
  $("statusTabs").addEventListener("click", (e) => {
    const btn = e.target.closest(".tab");
    if (!btn) return;
    document.querySelectorAll(".tab").forEach((t) => t.classList.remove("active"));
    btn.classList.add("active");
    currentStatus = btn.dataset.status;
    refreshGallery();
  });
  $("searchInput").addEventListener("input", (e) => {
    currentSearch = e.target.value;
    refreshGallery();
  });
  $("deviceFilter").addEventListener("change", (e) => {
    currentDevice = e.target.value;
    refreshGallery();
  });
  $("refreshBtn").addEventListener("click", refreshAll);

  // Token modal
  $("tokenBtn").addEventListener("click", () => {
    $("tokenInput").value = getToken();
    $("tokenModal").classList.remove("hidden");
  });
  $("closeTokenBtn").addEventListener("click", () => $("tokenModal").classList.add("hidden"));
  $("saveTokenBtn").addEventListener("click", () => {
    localStorage.setItem(TOKEN_KEY, $("tokenInput").value.trim());
    $("tokenModal").classList.add("hidden");
    refreshAll();
  });
  $("clearTokenBtn").addEventListener("click", () => {
    localStorage.removeItem(TOKEN_KEY);
    $("tokenInput").value = "";
    refreshAll();
  });

  function startPolling() {
    if (pollTimer) clearInterval(pollTimer);
    pollTimer = setInterval(() => {
      if ($("autoRefresh").checked && $("editorModal").classList.contains("hidden")) {
        refreshAll();
      }
    }, 2000);
  }

  refreshAll();
  startPolling();
})();
