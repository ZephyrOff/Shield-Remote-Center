/* Lovelace cards of SRC - Shield Remote Center: navigation, keyboard and player. */

const TEXTS = {
  en: {
    up: "Up", down: "Down", left: "Left", right: "Right", ok: "OK",
    trackpad: "Trackpad: swipe to move, tap for OK", keyboard: "Shield keyboard",
    field: "Text field of the TV", close: "Close", clear: "Clear", space: "Space",
    erase: "Erase", submit: "Enter", idle: "Nothing playing", play: "Play or pause",
    next: "Next", previous: "Previous", missing: "Entity not found",
  },
  fr: {
    up: "Haut", down: "Bas", left: "Gauche", right: "Droite", ok: "OK",
    trackpad: "Trackpad : glisser pour se déplacer, toucher pour OK", keyboard: "Clavier de la Shield",
    field: "Champ de saisie de la TV", close: "Fermer", clear: "Vider", space: "Espace",
    erase: "Effacer", submit: "Valider", idle: "Aucune lecture en cours", play: "Lecture ou pause",
    next: "Suivant", previous: "Précédent", missing: "Entité introuvable",
  },
};

const LONG_PRESS = 500;
const SWIPE_MIN = 20;
const SWIPE_STEP = 80;

const STYLE = `
  ha-card { padding: 16px; }
  button {
    font: inherit; color: var(--primary-text-color); cursor: pointer; border: 0;
    background: var(--secondary-background-color); border-radius: 14px; min-height: 48px;
    touch-action: manipulation; user-select: none; -webkit-user-select: none;
  }
  button:active, button.pressed { background: var(--primary-color); color: var(--text-primary-color); }
`;

class SrcCard extends HTMLElement {
  setConfig(config) {
    if (!config.entity) throw new Error("entity is required");
    this.config = config;
    this._built = false;
    if (this._hass) this.hass = this._hass;
  }

  set hass(hass) {
    this._hass = hass;
    if (!this.config) return;
    if (!this._built) {
      this.shadowRoot || this.attachShadow({ mode: "open" });
      this.shadowRoot.innerHTML = "";
      const style = document.createElement("style");
      style.textContent = STYLE + this.constructor.style;
      this.shadowRoot.append(style);
      this.build();
      this._built = true;
    }
    this.update();
  }

  get t() {
    return TEXTS[(this._hass?.language || "en").split("-")[0]] || TEXTS.en;
  }

  get stateObj() {
    return this._hass.states[this.config.entity];
  }

  call(domain, service, data = {}) {
    return this._hass.callService(domain, service, { entity_id: this.config.entity, ...data });
  }

  el(tag, properties = {}, ...children) {
    const element = document.createElement(tag);
    for (const [key, value] of Object.entries(properties)) {
      if (key === "label") element.setAttribute("aria-label", value);
      else element[key] = value;
    }
    element.append(...children);
    return element;
  }

  update() {}

  getCardSize() {
    return 4;
  }
}

/* Arrows or trackpad, chosen in the configuration of the card. */
class SrcNavigationCard extends SrcCard {
  static style = `
    .dpad { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px; }
    .dpad button { height: 80px; font-size: 22px; touch-action: none; }
    .dpad .ok { border-radius: 40px; background: var(--primary-color); color: var(--text-primary-color); font-weight: 700; font-size: 18px; }
    .dpad .pressed { filter: brightness(1.3); }
    .pad { width: 100%; height: 260px; touch-action: none; border-radius: 20px; }
  `;

  static getStubConfig(hass) {
    return { entity: Object.keys(hass.states).find((id) => id.startsWith("remote.")) || "", mode: "dpad" };
  }

  static getConfigForm() {
    return {
      schema: [
        { name: "entity", required: true, selector: { entity: { domain: "remote", integration: "shield_remote_center" } } },
        { name: "mode", default: "dpad", selector: { select: { mode: "dropdown", options: [
          { value: "dpad", label: "Arrows / Flèches" }, { value: "trackpad", label: "Trackpad" },
        ] } } },
      ],
    };
  }

  send(command, data = {}) {
    navigator.vibrate?.(10);
    this.call("remote", "send_command", { command: [command], ...data });
  }

  build() {
    const card = this.el("ha-card");
    card.append(this.config.mode === "trackpad" ? this.trackpad() : this.dpad());
    this.shadowRoot.append(card);
  }

  dpad() {
    const key = (command, label, text, className = "") => {
      const button = this.el("button", { textContent: text, label, className, type: "button" });
      let timer;
      let long = false;
      const release = () => {
        clearTimeout(timer);
        button.classList.remove("pressed");
      };
      button.addEventListener("pointerdown", () => {
        long = false;
        button.classList.add("pressed");
        timer = setTimeout(() => {
          long = true;
          this.send(command, { hold_secs: 0.8 });
        }, LONG_PRESS);
      });
      for (const type of ["pointerup", "pointerleave", "pointercancel"]) button.addEventListener(type, release);
      button.addEventListener("click", () => {
        if (!long) this.send(command);
        long = false;
      });
      button.addEventListener("contextmenu", (event) => event.preventDefault());
      return button;
    };
    const space = () => this.el("div");
    return this.el("div", { className: "dpad" },
      space(), key("DPAD_UP", this.t.up, "▲"), space(),
      key("DPAD_LEFT", this.t.left, "◀"), key("DPAD_CENTER", this.t.ok, "OK", "ok"), key("DPAD_RIGHT", this.t.right, "▶"),
      space(), key("DPAD_DOWN", this.t.down, "▼"), space());
  }

  trackpad() {
    const pad = this.el("button", { className: "pad", label: this.t.trackpad, type: "button" });
    let start = null;
    pad.addEventListener("pointerdown", (event) => {
      start = { x: event.clientX, y: event.clientY };
      pad.setPointerCapture?.(event.pointerId);
    });
    pad.addEventListener("pointercancel", () => { start = null; });
    pad.addEventListener("pointerup", (event) => {
      if (!start) return;
      const dx = event.clientX - start.x;
      const dy = event.clientY - start.y;
      start = null;
      const distance = Math.max(Math.abs(dx), Math.abs(dy));
      if (distance < SWIPE_MIN) return this.send("DPAD_CENTER");
      const direction = Math.abs(dx) > Math.abs(dy) ? (dx > 0 ? "RIGHT" : "LEFT") : dy > 0 ? "DOWN" : "UP";
      const steps = Math.max(1, Math.round(distance / SWIPE_STEP));
      this.send(`DPAD_${direction}`, steps > 1 ? { num_repeats: steps, delay_secs: 0.1 } : {});
    });
    return pad;
  }
}

/* A button, large or compact, opening a live keyboard. */
class SrcKeyboardCard extends SrcCard {
  static style = `
    :host([compact]) { display: inline-block; }
    ha-card { padding: 0; }
    .open { width: 100%; min-height: 64px; font-weight: 600; background: transparent; }
    :host([compact]) .open { width: 56px; min-height: 56px; font-size: 24px; }
    dialog {
      width: min(440px, 100vw); box-sizing: border-box; border: 0; border-radius: 24px 24px 0 0;
      margin: auto auto 0; padding: 16px 12px; max-width: 100vw;
      background: var(--card-background-color); color: var(--primary-text-color);
    }
    dialog::backdrop { background: rgba(0, 0, 0, 0.6); }
    .panel { display: flex; flex-direction: column; gap: 8px; }
    .head { display: flex; justify-content: space-between; align-items: center; font-size: 13px; color: var(--secondary-text-color); }
    .head button { padding: 0 14px; }
    input {
      font: inherit; font-size: 18px; padding: 12px; border-radius: 12px; border: 2px solid var(--primary-color);
      background: var(--primary-background-color); color: var(--primary-text-color);
    }
    .row { display: flex; gap: 4px; justify-content: center; }
    .row button { flex: 1 1 0; min-width: 0; padding: 0; border-radius: 8px; }
    .actions { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 6px; }
    .actions .submit { background: var(--primary-color); color: var(--text-primary-color); font-weight: 700; }
  `;

  static getStubConfig(hass) {
    return { entity: Object.keys(hass.states).find((id) => id.startsWith("media_player.shield")) || "", size: "large" };
  }

  static getConfigForm() {
    return {
      schema: [
        { name: "entity", required: true, selector: { entity: { domain: "media_player", integration: "shield_remote_center" } } },
        { name: "size", default: "large", selector: { select: { mode: "dropdown", options: [
          { value: "large", label: "Large / Grand" }, { value: "compact", label: "Compact / Petit" },
        ] } } },
        { name: "auto_open", default: false, selector: { boolean: {} } },
      ],
    };
  }

  build() {
    const compact = this.config.size === "compact";
    this.toggleAttribute("compact", compact);
    const open = this.el("button", {
      className: "open", type: "button", label: this.t.keyboard,
      textContent: compact ? "⌨" : `⌨  ${this.t.keyboard}`,
      onclick: () => this.open(),
    });

    this.input = this.el("input", { type: "text", label: this.t.field, autocomplete: "off", autocapitalize: "off", spellcheck: false });
    this.input.addEventListener("input", () => this.changed());
    this.input.addEventListener("keydown", (event) => {
      if (event.key === "Enter") this.submit();
    });

    const letters = (this._hass.language || "").startsWith("fr")
      ? ["1234567890", "azertyuiop", "qsdfghjklm", "wxcvbn.-@_"]
      : ["1234567890", "qwertyuiop", "asdfghjkl'", "zxcvbnm.-@"];
    const rows = letters.map((row) => this.el("div", { className: "row" }, ...[...row].map((letter) =>
      this.el("button", { type: "button", textContent: letter, onclick: () => this.edit(this.input.value + letter) }))));

    const action = (textContent, onclick, className = "") => this.el("button", { type: "button", textContent, onclick, className });
    this.dialog = this.el("dialog", {},
      this.el("div", { className: "panel" },
        this.el("div", { className: "head" },
          this.el("span", { textContent: this.t.field }),
          action(this.t.close, () => this.dialog.close())),
        this.input,
        ...rows,
        this.el("div", { className: "actions" },
          action(this.t.clear, () => this.edit("")),
          action(this.t.space, () => this.edit(this.input.value + " ")),
          action(`⌫ ${this.t.erase}`, () => this.edit([...this.input.value].slice(0, -1).join(""))),
          action(this.t.submit, () => this.submit(), "submit"))));
    this.shadowRoot.append(this.el("ha-card", {}, open), this.dialog);
  }

  open() {
    const attributes = this.stateObj?.attributes || {};
    this.input.type = attributes.keyboard_password ? "password" : "text";
    this.input.value = attributes.keyboard_text || "";
    this.sent = this.input.value;
    this.typedAt = 0;
    if (!this.dialog.open) this.dialog.showModal();
  }

  edit(value) {
    this.input.value = value;
    this.changed();
  }

  /* Send what changed. Only one request at a time, then the latest content. */
  async changed() {
    this.typedAt = Date.now();
    if (this.sending) return;
    this.sending = true;
    try {
      while (this.input.value !== this.sent) {
        const value = this.input.value;
        if (this.stateObj?.attributes.keyboard_active) {
          await this.call("shield_remote_center", "send_text", { text: value, replace: true });
        } else {
          // No field to replace: erase and type, like with a remote control
          const before = [...this.sent];
          const after = [...value];
          let same = 0;
          while (same < before.length && before[same] === after[same]) same++;
          if (before.length > same) await this.call("shield_remote_center", "delete_text", { count: before.length - same });
          if (after.length > same) await this.call("shield_remote_center", "send_text", { text: after.slice(same).join("") });
        }
        this.sent = value;
      }
    } catch (error) {
      this.sent = this.input.value;
    } finally {
      this.sending = false;
      this.typedAt = Date.now();
    }
  }

  async submit() {
    await this.changed();
    await this.call("shield_remote_center", "submit_text");
    this.dialog.close();
  }

  update() {
    const attributes = this.stateObj?.attributes || {};
    const active = !!attributes.keyboard_active;
    if (this.config.auto_open) {
      if (active && this.wasActive === false && !this.dialog.open) {
        this.open();
        this.opened = true;
      } else if (!active && this.opened) {
        this.dialog.close();
        this.opened = false;
      }
    }
    this.wasActive = active;
    // Follow what is typed with the remote control, without undoing what is being typed here
    if (this.dialog.open && active && !attributes.keyboard_password && !this.sending && Date.now() - this.typedAt > 1500) {
      this.input.value = this.sent = attributes.keyboard_text || "";
    }
  }

  getCardSize() {
    return 1;
  }
}

const SUPPORT = { pause: 1, previous: 16, next: 32, play: 16384 };

class SrcPlayerCard extends SrcCard {
  static style = `
    ha-card { padding: 0; overflow: hidden; }
    .art { height: 200px; background-position: center; background-size: cover; }
    .body { padding: 16px; display: flex; flex-direction: column; gap: 10px; }
    .title { font-size: 20px; font-weight: 600; }
    .subtitle { font-size: 14px; color: var(--secondary-text-color); }
    .bar { height: 6px; border-radius: 3px; background: var(--divider-color); }
    .bar div { height: 6px; border-radius: 3px; background: var(--primary-color); }
    .buttons { display: grid; grid-auto-flow: column; grid-auto-columns: minmax(0, 1fr); gap: 8px; }
    [hidden] { display: none !important; }
  `;

  static getStubConfig(hass) {
    return { entity: Object.keys(hass.states).find((id) => id.startsWith("media_player.shield")) || "" };
  }

  static getConfigForm() {
    return { schema: [{ name: "entity", required: true, selector: { entity: { domain: "media_player" } } }] };
  }

  build() {
    const button = (text, label, service) => this.el("button", {
      type: "button", textContent: text, label, onclick: () => this.call("media_player", service),
    });
    this.art = this.el("div", { className: "art" });
    this.heading = this.el("div", { className: "title" });
    this.subtitle = this.el("div", { className: "subtitle" });
    this.progress = this.el("div");
    this.bar = this.el("div", { className: "bar" }, this.progress);
    this.previous = button("⏮", this.t.previous, "media_previous_track");
    this.playPause = button("▶", this.t.play, "media_play_pause");
    this.next = button("⏭", this.t.next, "media_next_track");
    this.buttons = this.el("div", { className: "buttons" }, this.previous, this.playPause, this.next);
    this.shadowRoot.append(this.el("ha-card", {}, this.art,
      this.el("div", { className: "body" }, this.heading, this.subtitle, this.bar, this.buttons)));
  }

  connectedCallback() {
    this.timer = setInterval(() => this._built && this.updateProgress(), 1000);
  }

  disconnectedCallback() {
    clearInterval(this.timer);
  }

  update() {
    const state = this.stateObj;
    const attributes = state?.attributes || {};
    const playing = state?.state === "playing" || state?.state === "paused";
    const picture = playing && attributes.entity_picture;
    this.art.hidden = !picture;
    this.art.style.backgroundImage = picture ? `url("${this._hass.hassUrl ? this._hass.hassUrl(picture) : picture}")` : "";
    const name = attributes.friendly_name || this.config.entity;
    this.heading.textContent = !state ? this.t.missing : playing ? attributes.media_title || attributes.app_name || name : name;
    this.subtitle.textContent = playing
      ? [attributes.media_artist, attributes.media_title ? attributes.app_name : null].filter(Boolean).join(" · ")
      : state ? this.t.idle : this.config.entity;
    const features = attributes.supported_features || 0;
    this.previous.hidden = !(features & SUPPORT.previous);
    this.next.hidden = !(features & SUPPORT.next);
    this.playPause.hidden = !(features & (SUPPORT.play | SUPPORT.pause));
    this.playPause.textContent = state?.state === "playing" ? "⏸" : "▶";
    this.buttons.hidden = !playing;
    this.updateProgress();
  }

  updateProgress() {
    const state = this.stateObj;
    const attributes = state?.attributes || {};
    const duration = attributes.media_duration;
    let position = attributes.media_position;
    const playing = state?.state === "playing" || state?.state === "paused";
    this.bar.hidden = !playing || !duration || position === undefined;
    if (this.bar.hidden) return;
    if (state.state === "playing" && attributes.media_position_updated_at) {
      position += (Date.now() - Date.parse(attributes.media_position_updated_at)) / 1000;
    }
    this.progress.style.width = `${Math.min(100, Math.max(0, (position / duration) * 100))}%`;
  }
}

window.customCards = window.customCards || [];
for (const [type, constructor, name, description] of [
  ["src-navigation-card", SrcNavigationCard, "SRC navigation", "Arrows or trackpad for the Shield"],
  ["src-keyboard-card", SrcKeyboardCard, "SRC keyboard", "Live keyboard of the Shield"],
  ["src-player-card", SrcPlayerCard, "SRC player", "What the Shield is playing"],
]) {
  if (!customElements.get(type)) {
    customElements.define(type, constructor);
    window.customCards.push({ type, name, description });
  }
}
