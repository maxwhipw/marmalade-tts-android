// The site's own light/dark choice, set before the page is drawn.
(() => {
  const root = document.documentElement;
  const KEY = "mtts-theme"; // shared with the main page
  try {
    if (localStorage.getItem(KEY) === "dark") root.dataset.theme = "dark";
  } catch {}
  addEventListener("DOMContentLoaded", () => {
    const button = /** @type {HTMLButtonElement} */ (document.getElementById("theme"));
    const show = () => button.setAttribute("aria-pressed", String(root.dataset.theme === "dark"));
    show();
    button.addEventListener("click", () => {
      if (root.dataset.theme === "dark") delete root.dataset.theme;
      else root.dataset.theme = "dark";
      show();
      try {
        localStorage.setItem(KEY, root.dataset.theme ?? "light");
      } catch {}
    });
  });
})();
