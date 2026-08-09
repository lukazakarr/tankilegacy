(() => {
  const slider = document.querySelector(".slider");
  if (!slider) return;

  const track = slider.querySelector(".slider-track");
  const slides = Array.from(slider.querySelectorAll(".slide"));
  const prevBtn = slider.querySelector(".slider-prev");
  const nextBtn = slider.querySelector(".slider-next");
  const dotsWrap = slider.querySelector(".slider-dots");
  const autoplayMs = Number(slider.dataset.autoplay) || 0;
  const reduced = window.matchMedia("(prefers-reduced-motion: reduce)").matches;

  let index = 0;
  let timer = null;

  if (slides.length < 2) {
    prevBtn.hidden = true;
    nextBtn.hidden = true;
    dotsWrap.hidden = true;
    slides[0]?.classList.add("is-active");
    return;
  }

  const dots = slides.map((_, i) => {
    const dot = document.createElement("button");
    dot.type = "button";
    dot.className = "slider-dot";
    dot.setAttribute("aria-label", `Slide ${i + 1}`);
    dot.addEventListener("click", () => {
      goTo(i);
      restartAutoplay();
    });
    dotsWrap.appendChild(dot);
    return dot;
  });

  function goTo(next) {
    index = (next + slides.length) % slides.length;
    track.style.transform = `translateX(-${index * 100}%)`;
    slides.forEach((slide, i) => slide.classList.toggle("is-active", i === index));
    dots.forEach((dot, i) => dot.classList.toggle("is-active", i === index));
  }

  function startAutoplay() {
    if (!autoplayMs || reduced) return;
    timer = setInterval(() => goTo(index + 1), autoplayMs);
  }

  function restartAutoplay() {
    if (timer) clearInterval(timer);
    startAutoplay();
  }

  prevBtn.addEventListener("click", () => {
    goTo(index - 1);
    restartAutoplay();
  });

  nextBtn.addEventListener("click", () => {
    goTo(index + 1);
    restartAutoplay();
  });

  slider.addEventListener("keydown", (event) => {
    if (event.key === "ArrowLeft") {
      goTo(index - 1);
      restartAutoplay();
    } else if (event.key === "ArrowRight") {
      goTo(index + 1);
      restartAutoplay();
    }
  });

  // Touch swipe
  let startX = 0;
  let swiping = false;

  slider.addEventListener(
    "touchstart",
    (event) => {
      startX = event.touches[0].clientX;
      swiping = true;
    },
    { passive: true }
  );

  slider.addEventListener(
    "touchend",
    (event) => {
      if (!swiping) return;
      swiping = false;
      const dx = event.changedTouches[0].clientX - startX;
      if (Math.abs(dx) > 45) {
        goTo(dx < 0 ? index + 1 : index - 1);
        restartAutoplay();
      }
    },
    { passive: true }
  );

  // Pause autoplay while hovering
  slider.addEventListener("mouseenter", () => {
    if (timer) clearInterval(timer);
  });
  slider.addEventListener("mouseleave", startAutoplay);

  goTo(0);
  startAutoplay();
})();
