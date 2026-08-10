(function () {
  var map = window.WAR_MAP;
  if (!map) return;

  var svgNS = "http://www.w3.org/2000/svg";
  var territoriesG = document.getElementById("territories");
  var bordersG = document.getElementById("borders");
  var iconsG = document.getElementById("icons");
  var labelsG = document.getElementById("labels");
  var inspector = document.getElementById("inspector");
  var inspectorName = document.getElementById("inspector-name");
  var inspectorMeta = document.getElementById("inspector-meta");
  var timerEl = document.getElementById("turn-timer");
  var turnEl = document.getElementById("turn-number");
  var selectedId = null;
  var fragTerr = document.createDocumentFragment();
  var fragBord = document.createDocumentFragment();
  var fragIcon = document.createDocumentFragment();
  var fragLab = document.createDocumentFragment();

  turnEl.textContent = String(map.turn);
  document.getElementById("score-bears").textContent = map.factions.bears.score + " / " + map.goal;
  document.getElementById("score-lions").textContent = map.factions.lions.score + " / " + map.goal;
  document.getElementById("score-wolves").textContent = map.factions.wolves.score + " / " + map.goal;

  function el(name, attrs) {
    var node = document.createElementNS(svgNS, name);
    if (attrs) {
      for (var k in attrs) {
        if (Object.prototype.hasOwnProperty.call(attrs, k)) node.setAttribute(k, attrs[k]);
      }
    }
    return node;
  }

  function pointsAttr(pts) {
    var s = "";
    for (var i = 0; i < pts.length; i++) {
      if (i) s += " ";
      s += pts[i][0] + "," + pts[i][1];
    }
    return s;
  }

  function starPoints(cx, cy, r) {
    var pts = [];
    for (var i = 0; i < 5; i++) {
      var a = -Math.PI / 2 + (i * 2 * Math.PI) / 5;
      var b = a + Math.PI / 5;
      pts.push([cx + Math.cos(a) * r, cy + Math.sin(a) * r]);
      pts.push([cx + Math.cos(b) * r * 0.42, cy + Math.sin(b) * r * 0.42]);
    }
    return pointsAttr(pts);
  }

  function factionStyle(faction) {
    if (!faction) return { fill: "#3a3a3a", stroke: "#555555" };
    var f = map.factions[faction];
    return { fill: f.fill, stroke: f.stroke };
  }

  function factionLabel(faction) {
    if (!faction) return "Neutral";
    return map.factions[faction].label;
  }

  function render() {
    var list = map.territories;
    var i;
    var t;
    var style;
    var poly;
    var ring;
    var label;

    for (i = 0; i < list.length; i++) {
      t = list[i];
      style = factionStyle(t.faction);
      poly = el("polygon", {
        class: "territory",
        id: t.id,
        points: pointsAttr(t.points),
        fill: style.fill,
        stroke: style.stroke,
        "stroke-width": "1.25"
      });
      poly.__t = t;
      fragTerr.appendChild(poly);

      if (t.vp > 0) {
        ring = el("polygon", {
          class: "vp-ring vp-" + t.vp,
          points: pointsAttr(t.points)
        });
        fragBord.appendChild(ring);
      }
    }

    territoriesG.appendChild(fragTerr);
    bordersG.appendChild(fragBord);

    for (i = 0; i < list.length; i++) {
      t = list[i];
      if (t.kind === "capital") {
        fragIcon.appendChild(el("polygon", { class: "capital-star", points: starPoints(t.cx, t.cy - 10, 8) }));
      } else if (t.kind === "vault") {
        fragIcon.appendChild(
          el("rect", {
            class: "vault-square",
            x: String(t.cx - 5),
            y: String(t.cy - 14),
            width: "10",
            height: "10",
            rx: "1"
          })
        );
      }

      if (t.area && t.area < 2200 && t.kind === "normal") continue;

      label = el("text", {
        class: "territory-label",
        x: String(t.cx),
        y: String(t.cy + (t.kind === "normal" ? 0 : 8))
      });
      if (t.name.length > 12 || (t.area && t.area < 4200)) label.setAttribute("font-size", "11");
      label.textContent = t.name;
      fragLab.appendChild(label);
    }

    iconsG.appendChild(fragIcon);
    labelsG.appendChild(fragLab);

    territoriesG.addEventListener("mouseover", onTerrOver);
    territoriesG.addEventListener("mouseout", onTerrOut);
    territoriesG.addEventListener("click", onTerrClick);
  }

  function onTerrOver(e) {
    var t = e.target && e.target.__t;
    if (!t) return;
    e.target.classList.add("is-hover");
    showInspector(t);
  }

  function onTerrOut(e) {
    var t = e.target && e.target.__t;
    if (!t) return;
    e.target.classList.remove("is-hover");
    if (!selectedId) hideInspector();
    else {
      var sel = null;
      for (var i = 0; i < map.territories.length; i++) {
        if (map.territories[i].id === selectedId) {
          sel = map.territories[i];
          break;
        }
      }
      if (sel) showInspector(sel);
    }
  }

  function onTerrClick(e) {
    var t = e.target && e.target.__t;
    if (!t) return;
    if (selectedId) {
      var prev = document.getElementById(selectedId);
      if (prev) prev.classList.remove("is-selected");
    }
    selectedId = t.id;
    e.target.classList.add("is-selected");
    showInspector(t);
  }

  function showInspector(t) {
    inspector.hidden = false;
    inspectorName.textContent = t.name;
    var bits = [factionLabel(t.faction)];
    if (t.kind === "capital") bits.push("Capital");
    if (t.kind === "vault") bits.push("Vault");
    if (t.vp > 0) bits.push(t.vp + " VP / turn");
    inspectorMeta.textContent = bits.join(" · ");
  }

  function hideInspector() {
    inspector.hidden = true;
  }

  function formatRemain(ms) {
    if (ms < 0) ms = 0;
    var total = (ms / 1000) | 0;
    var h = (total / 3600) | 0;
    var m = ((total % 3600) / 60) | 0;
    var s = total % 60;
    return h + "h " + m + "m " + s + "s";
  }

  function tick() {
    timerEl.textContent = formatRemain(map.turnEndsAt - Date.now());
  }

  render();
  tick();
  setInterval(tick, 1000);
})();
