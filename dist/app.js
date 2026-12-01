const byId = (id) => document.getElementById(id);
const ui = {
  form: byId('join-form'), invite: byId('invite'), error: byId('form-error'),
  joined: byId('joined'), heading: byId('join-heading'), leave: byId('leave'),
  screen: byId('screen'), video: byId('video'), placeholder: byId('placeholder'),
  title: byId('screen-title'), detail: byId('screen-detail'), dot: byId('status-dot'),
  status: byId('status'), liveTag: byId('live-tag'), sound: byId('sound'),
  fullscreen: byId('fullscreen'), quality: byId('quality'),
  videoDetails: byId('video-details'), videoStats: byId('video-stats'),
};

const iceServers = [
  { urls: 'stun:stun.l.google.com:19302' },
  {
    urls: ['turn:eu-0.turn.peerjs.com:3478', 'turn:us-0.turn.peerjs.com:3478',
      'turn:us-0.turn.peerjs.com:3478?transport=tcp'],
    username: 'peerjs', credential: 'peerjsp',
  },
];

const roomPattern = /^[a-f0-9]{32}$/;
let session = null;

function getRoom(text) {
  if (roomPattern.test(text)) return text;
  try {
    const url = new URL(text, location.href);
    const candidate = new URLSearchParams(url.hash.slice(1)).get('sala');
    return roomPattern.test(candidate ?? '') ? candidate : null;
  } catch {
    return null;
  }
}

function randomId() {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)),
    (byte) => byte.toString(16).padStart(2, '0')).join('');
}

async function peerId(room, role) {
  const hash = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(room + ':' + role));
  return 'cineminha-' + Array.from(new Uint8Array(hash).slice(0, 16),
    (byte) => byte.toString(16).padStart(2, '0')).join('');
}

function showState(state, status, title, detail) {
  const live = state === 'live';
  ui.dot.dataset.state = state;
  ui.status.textContent = status;
  ui.title.textContent = title;
  ui.detail.textContent = detail;
  ui.screen.dataset.state = state;
  ui.liveTag.hidden = !live;
  ui.placeholder.hidden = live;
  ui.video.hidden = !ui.video.srcObject;
  ui.quality.hidden = !live || !ui.quality.textContent;
  ui.videoDetails.hidden = !live || !ui.videoStats.textContent;
  ui.sound.disabled = !live;
  ui.fullscreen.disabled = !live;
}

function updateSound() {
  const label = ui.video.muted ? 'Ativar som' : 'Silenciar';
  ui.sound.setAttribute('aria-label', label);
  ui.sound.title = label;
  ui.sound.querySelector('.icon').textContent = ui.video.muted ? 'volume_off' : 'volume_up';
}

function send(current, type, payload) {
  if (current.socket?.readyState !== WebSocket.OPEN) return;
  current.socket.send(JSON.stringify(payload ? { type, dst: current.host, payload } : { type }));
}

function hasConnectedMedia(current) {
  return current.connection?.pc.connectionState === 'connected';
}

function clearConnection(current) {
  clearTimeout(current.retry);
  current.retry = null;
  if (current.connection) {
    clearInterval(current.connection.qualityInterval);
    current.connection.pc.onconnectionstatechange = null;
    current.connection.pc.close();
  }
  current.connection = null;
  ui.video.onloadeddata = null;
  ui.video.onplaying = null;
  ui.video.srcObject = null;
  ui.video.hidden = true;
  ui.quality.textContent = '';
  ui.quality.hidden = true;
  ui.videoStats.textContent = '';
  ui.videoDetails.hidden = true;
}

function retryOffer(current, detail = 'Peça para a outra pessoa iniciar a transmissão no Android.') {
  if (session !== current) return;
  clearConnection(current);
  showState('waiting', 'Aguardando transmissão', 'Aguardando o Android', detail);
  if (current.registered) current.retry = setTimeout(() => offer(current), 2400);
}

function videoDetails(reports, inbound, previous) {
  if (!inbound) return '';
  const codec = reports.get(inbound.codecId)?.mimeType?.split('/')[1];
  const pair = reports.get(reports.get(inbound.transportId)?.selectedCandidatePairId);
  const local = reports.get(pair?.localCandidateId);
  const remote = reports.get(pair?.remoteCandidateId);
  const viaRelay = local?.candidateType === 'relay' || remote?.candidateType === 'relay';
  const route = viaRelay ? 'Via retransmissor' : local && remote ? 'Conexão direta' : '';
  const roundTrip = pair?.currentRoundTripTime;
  const elapsed = previous?.id === inbound.id ? inbound.timestamp - previous.timestamp : 0;
  const details = [codec, route];
  if (elapsed > 0) {
    const bytes = inbound.bytesReceived - previous.bytesReceived;
    if (bytes >= 0) details.push(`${(bytes * 8 / elapsed / 1000).toFixed(2).replace('.', ',')} Mb/s`);
    const lost = Math.max(0, inbound.packetsLost - previous.packetsLost);
    const received = inbound.packetsReceived - previous.packetsReceived;
    if (received >= 0 && received + lost > 0) {
      details.push(`${(100 * lost / (received + lost)).toFixed(1).replace('.', ',')}% de perda`);
    }
  }
  if (Number.isFinite(roundTrip)) details.push(`${Math.round(roundTrip * 1000)} ms ida e volta`);
  if (Number.isFinite(inbound.freezeCount)) details.push(`Travadas: ${inbound.freezeCount}`);
  return details.filter(Boolean).join(' · ');
}

function playbackFrameRate(connection, fallback) {
  const quality = ui.video.getVideoPlaybackQuality?.();
  const frames = quality?.totalVideoFrames - quality?.droppedVideoFrames;
  if (!Number.isFinite(frames)) return fallback;

  const time = performance.now();
  const previous = connection.previousPlayback;
  connection.previousPlayback = { frames, time };
  if (previous && time > previous.time && frames >= previous.frames) {
    return (frames - previous.frames) * 1000 / (time - previous.time);
  }
  return fallback;
}

function safeFrameRate(value) {
  return Number.isFinite(value) && value >= 0 && value <= 240 ? Math.round(value) : null;
}

async function offer(current) {
  if (session !== current || !current.registered) return;
  clearConnection(current);
  const pc = new RTCPeerConnection({ iceServers, bundlePolicy: 'max-bundle' });
  const connection = { pc, id: 'mc-' + randomId(), incoming: [], outgoing: [], sent: false };
  current.connection = connection;
  const stream = new MediaStream();
  const active = () => session === current && current.connection === connection;

  const videoInput = pc.addTransceiver('video', { direction: 'recvonly' });
  pc.addTransceiver('audio', { direction: 'recvonly' });
  try {
    const videoStats = pc.createDataChannel?.('cineminha-video-stats', { ordered: false, maxRetransmits: 0 });
    if (videoStats) videoStats.onmessage = ({ data }) => {
      if (!active() || typeof data !== 'string' || data.length > 256) return;
      try {
        const report = JSON.parse(data);
        connection.senderVideo = {
          captureFps: safeFrameRate(report?.captureFps),
          sentFps: safeFrameRate(report?.sentFps),
          receivedAt: performance.now(),
        };
      } catch {
        // A diagnostic message must never interrupt playback.
      }
    };
  } catch {
    // Playback is available even when the browser cannot open a data channel.
  }
  const codecs = globalThis.RTCRtpReceiver?.getCapabilities?.('video')?.codecs;
  const isH264 = (codec) => codec.mimeType.toLowerCase() === 'video/h264';
  if (codecs?.some(isH264)) {
    try {
      videoInput.setCodecPreferences?.([...codecs.filter(isH264), ...codecs.filter(codec => !isH264(codec))]);
    } catch {
      // The browser can still negotiate with its default capabilities.
    }
  }

  async function updateQuality() {
    if (!active() || ui.screen.dataset.state !== 'live') return;
    const reports = await pc.getStats().catch(() => null);
    if (!active() || ui.screen.dataset.state !== 'live') return;
    const { videoWidth, videoHeight } = ui.video;
    if (!videoWidth || !videoHeight) return;
    const inbound = reports && Array.from(reports.values()).find(report =>
      report.type === 'inbound-rtp' && (report.kind ?? report.mediaType) === 'video');
    const fps = playbackFrameRate(connection, inbound?.framesPerSecond);
    ui.quality.textContent = `${videoWidth} × ${videoHeight}` +
      (Number.isFinite(fps) ? ` · ${Math.round(fps)} fps` : '');
    ui.quality.hidden = false;
    const sender = performance.now() - connection.senderVideo?.receivedAt < 6000
      ? connection.senderVideo : null;
    const rates = [
      ['Captura', sender?.captureFps],
      ['Envio', sender?.sentFps],
      ['Reprodução', fps],
    ].filter(([, rate]) => Number.isFinite(rate))
      .map(([name, rate]) => `${name} ${Math.round(rate)} fps`);
    ui.videoStats.textContent = [
      ...rates,
      videoDetails(reports, inbound, connection.previousVideo),
    ].filter(Boolean).join(' · ');
    ui.videoDetails.hidden = !ui.videoStats.textContent;
    connection.previousVideo = inbound;
  }
  pc.onicecandidate = ({ candidate }) => {
    if (!candidate || !active()) return;
    const message = { type: 'media', connectionId: connection.id, candidate: candidate.toJSON() };
    if (connection.sent) send(current, 'CANDIDATE', message);
    else connection.outgoing.push(message);
  };
  pc.ontrack = ({ track }) => {
    if (active()) stream.addTrack(track);
  };
  pc.onconnectionstatechange = () => {
    if (!active()) return;
    if (pc.connectionState === 'connected') {
      clearTimeout(current.retry);
      if (ui.video.srcObject === stream && ui.screen.dataset.state === 'live') {
        current.retry = null;
        showState('live', 'Transmissão ao vivo', '', '');
        return;
      }
      const showFirstFrame = () => {
        if (!active() || pc.connectionState !== 'connected' || !ui.video.videoWidth) return;
        clearTimeout(current.retry);
        current.retry = null;
        showState('live', 'Transmissão ao vivo', '', '');
        if (!connection.qualityInterval) {
          connection.qualityInterval = setInterval(updateQuality, 2000);
          updateQuality();
        }
      };
      current.retry = setTimeout(() => {
        retryOffer(current, 'O vídeo não chegou. Estamos tentando reconectar.');
      }, 15000);
      ui.video.onloadeddata = showFirstFrame;
      ui.video.onplaying = showFirstFrame;
      ui.video.srcObject = stream;
      showState('waiting', 'Aguardando imagem', 'Conectando à sessão',
        'Aguardando o primeiro quadro do vídeo.');
      if (ui.video.readyState >= HTMLMediaElement.HAVE_CURRENT_DATA) showFirstFrame();
      ui.video.play().catch(() => {
        ui.video.muted = true;
        updateSound();
        ui.video.play().catch(() => {});
      });
    } else if (pc.connectionState === 'failed' || pc.connectionState === 'closed') {
      retryOffer(current, 'A conexão caiu. Estamos tentando reconectar.');
    } else if (pc.connectionState === 'disconnected') {
      clearTimeout(current.retry);
      if (ui.screen.dataset.state === 'live') {
        ui.dot.dataset.state = 'waiting';
        ui.status.textContent = 'Conexão instável';
      } else {
        showState('waiting', 'Reconectando', 'Reconectando à sessão', 'Aguardando a conexão com o Android.');
      }
      current.retry = setTimeout(() => retryOffer(current), 7000);
    }
  };

  try {
    await pc.setLocalDescription(await pc.createOffer());
    if (!active()) return;
    send(current, 'OFFER', { type: 'media', connectionId: connection.id, sdp: pc.localDescription });
    connection.sent = true;
    for (const candidate of connection.outgoing) send(current, 'CANDIDATE', candidate);
    current.retry = setTimeout(() => retryOffer(current), 24000);
  } catch {
    if (active()) retryOffer(current, 'Não foi possível conectar. Estamos tentando novamente.');
  }
}

async function handleSignal(current, data) {
  const { type, src, payload } = JSON.parse(data);
  if (type === 'OPEN') {
    current.registered = true;
    if (!hasConnectedMedia(current)) retryOffer(current, 'A transmissão começa assim que o Android conectar.');
    return;
  }
  if (type === 'ID-TAKEN') {
    if (!hasConnectedMedia(current)) {
      showState('waiting', 'Convite em uso', 'A sessão já está aberta',
        'Feche a outra aba ou aparelho que abriu este convite.');
    }
    return;
  }
  if (type === 'ERROR') {
    if (!hasConnectedMedia(current)) {
      showState('error', 'Servidor indisponível', 'Conexão indisponível', 'Aguarde enquanto tentamos reconectar.');
    }
    current.socket.close();
    return;
  }
  if (src !== current.host) return;
  if (type === 'LEAVE') {
    const endedConnection = payload?.connectionId;
    if (endedConnection ? endedConnection === current.connection?.id : !hasConnectedMedia(current)) {
      retryOffer(current, 'A transmissão foi encerrada no Android.');
    }
    return;
  }
  const connection = current.connection;
  if (!connection || payload?.connectionId !== connection.id) return;
  const { pc } = connection;
  if (type === 'EXPIRE') {
    if (!hasConnectedMedia(current)) retryOffer(current);
  } else if (type === 'ANSWER' && !pc.remoteDescription) {
    showState('waiting', 'Conectando', 'Conectando à sessão', 'O Android está preparando o vídeo.');
    await pc.setRemoteDescription(payload.sdp);
    for (const candidate of connection.incoming.splice(0)) await pc.addIceCandidate(candidate);
  } else if (type === 'CANDIDATE' && payload.candidate) {
    if (pc.remoteDescription) await pc.addIceCandidate(payload.candidate);
    else if (connection.incoming.length < 128) connection.incoming.push(payload.candidate);
  }
}

function openSignaling(current) {
  if (session !== current) return;
  const url = new URL('wss://0.peerjs.com/peerjs');
  url.search = new URLSearchParams({ key: 'peerjs', id: current.viewer, token: current.token, version: '1.5.5' });
  current.socket = new WebSocket(url);
  current.socket.onmessage = ({ data }) => {
    if (session !== current) return;
    // Apply the answer before any candidates arriving in subsequent messages.
    current.signals = current.signals.then(() => {
      if (session === current) return handleSignal(current, data);
    }).catch(() => {
      if (session === current && !hasConnectedMedia(current)) retryOffer(current);
    });
  };
  current.socket.onclose = () => {
    if (session !== current) return;
    current.registered = false;
    if (!hasConnectedMedia(current)) {
      clearConnection(current);
      if (ui.status.textContent !== 'Convite em uso') {
        showState('waiting', 'Reconectando', 'Reconectando à sessão', 'Aguardando o servidor de conexão.');
      }
    }
    current.reconnect = setTimeout(() => openSignaling(current), 3500);
  };
}

function markInviteError(message) {
  ui.error.textContent = message;
  ui.error.hidden = false;
  ui.invite.setAttribute('aria-invalid', 'true');
  ui.invite.setAttribute('aria-describedby', 'form-error');
  ui.invite.focus();
}

async function join(room) {
  if (session) return;
  if (!globalThis.RTCPeerConnection || !globalThis.crypto?.subtle) {
    markInviteError('Abra o convite no Chrome, Safari ou Firefox atualizado.');
    return;
  }
  const current = { token: randomId(), signals: Promise.resolve(), registered: false };
  session = current;
  history.replaceState(null, '', '#sala=' + room);
  ui.error.hidden = true;
  ui.invite.removeAttribute('aria-invalid');
  ui.invite.removeAttribute('aria-describedby');
  ui.form.hidden = true;
  ui.joined.hidden = false;
  ui.heading.textContent = 'Sua sessão';
  showState('waiting', 'Conectando', 'Entrando na sessão', 'Aguardando conexão com o Android.');
  const [host, viewer] = await Promise.all([peerId(room, 'host'), peerId(room, 'viewer')]);
  if (session !== current) return;
  current.host = host;
  current.viewer = viewer;
  current.heartbeat = setInterval(() => send(current, 'HEARTBEAT'), 5000);
  openSignaling(current);
}

function leave() {
  const current = session;
  session = null;
  if (current) {
    if (current.connection) send(current, 'LEAVE', {
      type: 'media', connectionId: current.connection.id,
    });
    clearInterval(current.heartbeat);
    clearTimeout(current.reconnect);
    clearConnection(current);
    current.socket?.close();
  }
  history.replaceState(null, '', location.pathname + location.search);
  ui.video.muted = true;
  updateSound();
  ui.form.hidden = false;
  ui.joined.hidden = true;
  ui.invite.value = '';
  ui.heading.textContent = 'Entrar na sessão';
  showState('idle', 'Aguardando convite', 'A tela de vocês', 'Abra um convite para assistir à transmissão.');
}

ui.form.addEventListener('submit', (event) => {
  event.preventDefault();
  const room = getRoom(ui.invite.value.trim());
  if (room) join(room);
  else markInviteError('Cole o link completo gerado no app.');
});
ui.invite.addEventListener('input', () => {
  ui.error.hidden = true;
  ui.invite.removeAttribute('aria-invalid');
  ui.invite.removeAttribute('aria-describedby');
});
ui.leave.addEventListener('click', leave);
ui.sound.addEventListener('click', () => {
  ui.video.muted = !ui.video.muted;
  updateSound();
  ui.video.play().catch(() => {});
});
ui.fullscreen.addEventListener('click', () => {
  if (document.fullscreenElement) document.exitFullscreen()?.catch(() => {});
  else if (typeof ui.video.webkitEnterFullscreen === 'function') ui.video.webkitEnterFullscreen();
  else ui.screen.requestFullscreen?.().catch(() => {});
});
window.addEventListener('pagehide', (event) => {
  const current = session;
  if (!current) return;
  if (event.persisted) {
    current.registered = false;
    clearConnection(current);
  }
  current.socket?.close();
});
const invitation = new URLSearchParams(location.hash.slice(1)).get('sala');
if (roomPattern.test(invitation ?? '')) {
  ui.invite.value = location.href;
  join(invitation);
} else if (invitation !== null) {
  markInviteError('O convite é inválido. Peça um novo link.');
}
