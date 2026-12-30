const { JSDOM } = require("jsdom");
const fs = require("fs");
const assert = require("assert");
const dom = new JSDOM("<!doctype html><body></body>", { runScripts: "outside-only", pretendToBeVisual: true });
const { window } = dom;
window.HTMLDialogElement.prototype.showModal = function () { this.open = true; };
window.HTMLDialogElement.prototype.close = function () { this.open = false; };
window.eval(fs.readFileSync(require("path").join(__dirname, "../custom_components/shield_remote_center/frontend/src-cards.js"), "utf8"));
const calls = [];
const strict = assert.deepStrictEqual;
assert.deepStrictEqual = (a, b, m) => strict(JSON.parse(JSON.stringify(a)), JSON.parse(JSON.stringify(b)), m);
const attributes = { friendly_name: "Shield", keyboard_active: false, keyboard_text: "", supported_features: 16433 };
const hass = () => ({
  language: "fr",
  states: { "media_player.s": { state: "playing", attributes: { ...attributes } }, "remote.s": { state: "on", attributes: {} } },
  callService: async (domain, service, data) => { calls.push([domain, service, data]); await new Promise((r) => setTimeout(r, 5)); },
});
const make = (type, config) => {
  const card = window.document.createElement(type);
  card.setConfig(config);
  card.hass = hass();
  window.document.body.append(card);
  return card;
};
const pointer = (target, type, x = 0, y = 0) => target.dispatchEvent(new window.MouseEvent(type, { bubbles: true, clientX: x, clientY: y }));
const wait = (ms) => new Promise((r) => setTimeout(r, ms));
const last = () => calls[calls.length - 1];

(async () => {
  // Arrows only, no toggle button nor legend
  const dpad = make("src-navigation-card", { entity: "remote.s" });
  const keys = [...dpad.shadowRoot.querySelectorAll("button")];
  assert.deepStrictEqual(keys.map((b) => b.textContent), ["▲", "◀", "OK", "▶", "▼"]);
  keys[0].click();
  assert.deepStrictEqual(last(), ["remote", "send_command", { entity_id: "remote.s", command: ["DPAD_UP"] }]);
  calls.length = 0;
  pointer(keys[2], "pointerdown");
  await wait(600);
  pointer(keys[2], "pointerup");
  keys[2].click();
  assert.strictEqual(calls.length, 1, "a long press sends once");
  assert.strictEqual(last()[2].hold_secs, 0.8);

  const track = make("src-navigation-card", { entity: "remote.s", mode: "trackpad" });
  const pad = track.shadowRoot.querySelector(".pad");
  assert.strictEqual(track.shadowRoot.querySelectorAll("button").length, 1);
  assert.strictEqual(pad.textContent, "");
  pointer(pad, "pointerdown", 100, 100); pointer(pad, "pointerup", 105, 102);
  assert.deepStrictEqual(last()[2].command, ["DPAD_CENTER"]);
  pointer(pad, "pointerdown", 100, 100); pointer(pad, "pointerup", 270, 110);
  assert.deepStrictEqual(last()[2].command, ["DPAD_RIGHT"]);
  assert.strictEqual(last()[2].num_repeats, 2);
  pointer(pad, "pointerdown", 100, 100); pointer(pad, "pointerup", 100, 40);
  assert.deepStrictEqual(last()[2].command, ["DPAD_UP"]);

  // Keyboard without a text field: erase and type the difference
  const kb = make("src-keyboard-card", { entity: "media_player.s", size: "compact" });
  assert(kb.hasAttribute("compact"));
  kb.shadowRoot.querySelector(".open").click();
  const input = kb.shadowRoot.querySelector("input");
  calls.length = 0;
  kb.edit("ab"); await wait(30);
  kb.edit("a"); await wait(30);
  assert.deepStrictEqual(calls.map((c) => [c[1], c[2].text ?? c[2].count]), [["send_text", "ab"], ["delete_text", 1]]);

  // With a field: the content is replaced, and fast typing ends on the last value
  attributes.keyboard_active = true;
  kb.hass = hass();
  calls.length = 0;
  for (const value of ["s", "st", "str", "stra"]) kb.edit(value);
  await wait(60);
  assert(calls.length <= 2, "requests are not piled up");
  assert.deepStrictEqual(last()[2], { entity_id: "media_player.s", text: "stra", replace: true });
  assert.strictEqual(input.value, "stra");
  await kb.submit();
  assert.strictEqual(last()[1], "submit_text");

  // Opens by itself when a field takes the focus, and closes with it
  attributes.keyboard_active = false;
  const auto = make("src-keyboard-card", { entity: "media_player.s", auto_open: true });
  const dialog = auto.shadowRoot.querySelector("dialog");
  attributes.keyboard_active = true; auto.hass = hass();
  assert.strictEqual(dialog.open, true);
  attributes.keyboard_active = false; auto.hass = hass();
  assert.strictEqual(dialog.open, false);

  const player = make("src-player-card", { entity: "media_player.s" });
  calls.length = 0;
  const [previous, play, next] = player.shadowRoot.querySelectorAll("button");
  assert(!previous.hidden && !play.hidden && !next.hidden);
  play.click();
  assert.strictEqual(last()[1], "media_play_pause");
  assert.strictEqual(player.shadowRoot.querySelectorAll("img").length, 0);
  console.log("cards: all checks passed");
  window.close();
  process.exit(0);
})().catch((error) => { console.error(error.message); process.exit(1); });
