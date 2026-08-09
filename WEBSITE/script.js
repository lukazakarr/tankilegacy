const header = document.querySelector(".site-header");
const toggle = document.querySelector(".menu-toggle");
const panel = document.querySelector("#primary-nav");
const navLinks = document.querySelector(".nav-links");
const links = navLinks.querySelectorAll("a");
const langSwitcher = document.querySelector(".lang-switcher");
const langToggle = document.querySelector(".lang-toggle");
const langMenu = document.querySelector("#lang-menu");
const langCurrent = document.querySelector(".lang-current");
const langOptions = langMenu.querySelectorAll("[data-lang]");

const translations = {
  en: {
    "nav.home": "Home",
    "nav.news": "News",
    "nav.community": "Community",
    "about.title": "About",
    "about.text":
      "The classic OgTanks experience — rebuilt from the ground up. No pay-to-win. No compromise. Pure nostalgia, reborn.",
    "gallery.title": "Gallery",
    footer: "© 2026 OG Tanks. We are Not affiliated with Alternative Game LTD",
    openMenu: "Open menu",
    closeMenu: "Close menu",
    changeLanguage: "Change language",
  },
  ru: {
    "nav.home": "Главная",
    "nav.news": "Новости",
    "nav.community": "Сообщество",
    "about.title": "О проекте",
    "about.text":
      "Классический опыт OgTanks — пересобранный с нуля. Без pay-to-win. Без компромиссов. Чистая ностальгия, возрождённая.",
    "gallery.title": "Галерея",
    footer: "© 2026 OG Tanks. Мы не связаны с Alternative Game LTD",
    openMenu: "Открыть меню",
    closeMenu: "Закрыть меню",
    changeLanguage: "Сменить язык",
  },
  ua: {
    "nav.home": "Головна",
    "nav.news": "Новини",
    "nav.community": "Спільнота",
    "about.title": "Про проєкт",
    "about.text":
      "Класичний досвід OgTanks — зібраний з нуля. Без pay-to-win. Без компромісів. Чиста ностальгія, відроджена.",
    "gallery.title": "Галерея",
    footer: "© 2026 OG Tanks. Ми не пов’язані з Alternative Game LTD",
    openMenu: "Відкрити меню",
    closeMenu: "Закрити меню",
    changeLanguage: "Змінити мову",
  },
  ge: {
    "nav.home": "მთავარი",
    "nav.news": "სიახლეები",
    "nav.community": "საზოგადოება",
    "about.title": "შესახებ",
    "about.text":
      "კლასიკური OgTanks გამოცდილება — თავიდან აგებული. უპეი-თუ-უინი. უკომპრომისო. სუფთა ნოსტალგია, აღორძინებული.",
    "gallery.title": "გალერეა",
    footer: "© 2026 OG Tanks. ჩვენ არ ვართ დაკავშირებული Alternative Game LTD-თან",
    openMenu: "მენიუს გახსნა",
    closeMenu: "მენიუს დახურვა",
    changeLanguage: "ენის შეცვლა",
  },
};

const htmlLang = { en: "en", ru: "ru", ua: "uk", ge: "ka" };

let scrollQueued = false;

function setScrolled() {
  header.dataset.scrolled = window.scrollY > 12 ? "true" : "false";
  scrollQueued = false;
}

function onScroll() {
  if (scrollQueued) return;
  scrollQueued = true;
  requestAnimationFrame(setScrolled);
}

function setLangMenuOpen(open) {
  langToggle.setAttribute("aria-expanded", String(open));
  langMenu.hidden = !open;
}

function applyLanguage(lang) {
  const dict = translations[lang] || translations.en;
  document.documentElement.lang = htmlLang[lang] || "en";
  langCurrent.textContent = lang.toUpperCase();
  langToggle.setAttribute("aria-label", dict.changeLanguage);

  document.querySelectorAll("[data-i18n]").forEach((el) => {
    const key = el.getAttribute("data-i18n");
    if (dict[key]) el.textContent = dict[key];
  });

  langOptions.forEach((option) => {
    option.setAttribute("aria-selected", String(option.dataset.lang === lang));
  });

  const menuOpen = toggle.getAttribute("aria-expanded") === "true";
  toggle.setAttribute("aria-label", menuOpen ? dict.closeMenu : dict.openMenu);

  localStorage.setItem("ogtanks-lang", lang);
}

toggle.addEventListener("click", () => {
  const open = toggle.getAttribute("aria-expanded") === "true";
  const lang = localStorage.getItem("ogtanks-lang") || "en";
  const dict = translations[lang] || translations.en;
  toggle.setAttribute("aria-expanded", String(!open));
  toggle.setAttribute("aria-label", open ? dict.openMenu : dict.closeMenu);
  panel.classList.toggle("is-open", !open);
  if (!open) setLangMenuOpen(false);
});

links.forEach((link) => {
  link.addEventListener("click", () => {
    links.forEach((item) => item.removeAttribute("aria-current"));
    link.setAttribute("aria-current", "page");

    const lang = localStorage.getItem("ogtanks-lang") || "en";
    const dict = translations[lang] || translations.en;
    toggle.setAttribute("aria-expanded", "false");
    toggle.setAttribute("aria-label", dict.openMenu);
    panel.classList.remove("is-open");
    setLangMenuOpen(false);
  });
});

langToggle.addEventListener("click", (event) => {
  event.stopPropagation();
  const open = langToggle.getAttribute("aria-expanded") === "true";
  setLangMenuOpen(!open);
});

langOptions.forEach((option) => {
  option.addEventListener("click", () => {
    applyLanguage(option.dataset.lang);
    setLangMenuOpen(false);
  });
});

document.addEventListener("click", (event) => {
  if (!langSwitcher.contains(event.target)) setLangMenuOpen(false);
});

document.addEventListener("keydown", (event) => {
  if (event.key === "Escape") setLangMenuOpen(false);
});

window.addEventListener("scroll", onScroll, { passive: true });

const savedLang = localStorage.getItem("ogtanks-lang") || "en";
applyLanguage(savedLang);
setScrolled();
