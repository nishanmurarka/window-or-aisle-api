(function () {
  "use strict";

  const CSRF_STORAGE_KEY = "woa_csrf_token";
  const DEFAULT_CSRF_HEADER = "X-XSRF-TOKEN";
  const SCHEME_NAME = "applicationJwt";
  const REFRESH_URL = "/api/v1/auth/refresh";
  const CSRF_URL = "/api/v1/auth/csrf";
  const LOGIN_URL = "/oauth2/authorization/google";

  let inFlight = false;
  let bypassIntercept = false;
  let cachedHeaderName = DEFAULT_CSRF_HEADER;

  function showNotice(message, kind, includeLoginLink) {
    let box = document.getElementById("woa-auth-notice");
    if (!box) {
      box = document.createElement("div");
      box.id = "woa-auth-notice";
      box.style.cssText = [
        "position:fixed",
        "top:16px",
        "right:16px",
        "z-index:10000",
        "max-width:420px",
        "padding:12px 16px",
        "border-radius:6px",
        "font-family:sans-serif",
        "font-size:13px",
        "line-height:1.4",
        "box-shadow:0 4px 16px rgba(0,0,0,0.18)",
        "display:flex",
        "gap:10px",
        "align-items:flex-start",
      ].join(";");
      document.body.appendChild(box);
    }

    const palette =
      kind === "success"
        ? { bg: "#e9f7ef", fg: "#145a32", border: "#7dcea0" }
        : kind === "warn"
        ? { bg: "#fef5e7", fg: "#7e5109", border: "#f5cba7" }
        : { bg: "#fdedec", fg: "#78281f", border: "#f1948a" };

    box.style.background = palette.bg;
    box.style.color = palette.fg;
    box.style.border = "1px solid " + palette.border;
    box.textContent = "";

    const body = document.createElement("div");
    body.style.flex = "1";
    const text = document.createElement("span");
    text.textContent = message;
    body.appendChild(text);

    if (includeLoginLink) {
      body.appendChild(document.createTextNode(" "));
      const link = document.createElement("a");
      link.href = LOGIN_URL;
      link.textContent = "Sign in with Google";
      link.style.color = palette.fg;
      link.style.fontWeight = "600";
      link.style.textDecoration = "underline";
      body.appendChild(link);
    }

    const close = document.createElement("button");
    close.type = "button";
    close.textContent = "x";
    close.setAttribute("aria-label", "Close");
    close.style.cssText =
      "background:none;border:none;color:inherit;cursor:pointer;font-size:14px;padding:0;line-height:1;";
    close.addEventListener("click", function () {
      box.remove();
    });

    box.appendChild(body);
    box.appendChild(close);

    clearTimeout(box._timer);
    if (kind === "success") {
      box._timer = setTimeout(function () {
        box.remove();
      }, 5000);
    }
  }

  function isAlreadyAuthorized() {
    try {
      const authorized =
        window.ui &&
        window.ui.authSelectors &&
        window.ui.authSelectors.authorized &&
        window.ui.authSelectors.authorized();
      if (authorized && typeof authorized.get === "function") {
        return Boolean(authorized.get(SCHEME_NAME));
      }
    } catch (_) {
      // Fall back to DOM inspection below.
    }
    return false;
  }

  async function fetchAndStoreCsrf() {
    const res = await fetch(CSRF_URL, {
      method: "GET",
      credentials: "include",
      headers: { Accept: "application/json" },
    });
    if (!res.ok) {
      throw new Error("Failed to fetch CSRF token (HTTP " + res.status + ").");
    }
    const data = await res.json();
    if (!data || !data.token) {
      throw new Error("CSRF endpoint returned no token.");
    }
    cachedHeaderName = data.headerName || DEFAULT_CSRF_HEADER;
    localStorage.setItem(CSRF_STORAGE_KEY, data.token);
    return { headerName: cachedHeaderName, token: data.token };
  }

  async function getCsrf() {
    const stored = localStorage.getItem(CSRF_STORAGE_KEY);
    if (stored) {
      return { headerName: cachedHeaderName, token: stored };
    }
    return fetchAndStoreCsrf();
  }

  async function callRefresh(csrf) {
    return fetch(REFRESH_URL, {
      method: "POST",
      credentials: "include",
      headers: {
        Accept: "application/json",
        [csrf.headerName]: csrf.token,
      },
    });
  }

  function openDefaultModal(button) {
    bypassIntercept = true;
    try {
      button.click();
    } finally {
      bypassIntercept = false;
    }
  }

  async function authorizeFromRefresh(button) {
    inFlight = true;
    try {
      let csrf = await getCsrf();
      let res = await callRefresh(csrf);

      // If localStorage held a stale CSRF token (e.g. session cookie cleared), refresh it once.
      if (res.status === 403) {
        localStorage.removeItem(CSRF_STORAGE_KEY);
        csrf = await fetchAndStoreCsrf();
        res = await callRefresh(csrf);
      }

      if (res.ok) {
        const data = await res.json();
        if (!data || !data.accessToken) {
          throw new Error("Refresh response did not include an access token.");
        }
        if (!window.ui || typeof window.ui.preauthorizeApiKey !== "function") {
          throw new Error("Swagger UI instance is not ready.");
        }
        window.ui.preauthorizeApiKey(SCHEME_NAME, data.accessToken);
        const label =
          data.user && (data.user.email || data.user.id)
            ? data.user.email || data.user.id
            : "current user";
        showNotice(
          "Authorized as " + label + " (access token stored in memory only).",
          "success",
          false
        );
        return;
      }

      if (res.status === 401) {
        showNotice(
          "No active refresh session found. Paste a JWT manually or sign in first.",
          "warn",
          true
        );
        openDefaultModal(button);
        return;
      }

      showNotice(
        "Auto-authorization failed (HTTP " + res.status + "). You can paste a JWT manually.",
        "error",
        false
      );
      openDefaultModal(button);
    } catch (err) {
      showNotice(
        (err && err.message ? err.message : "Auto-authorization failed.") +
          " You can paste a JWT manually.",
        "error",
        false
      );
      openDefaultModal(button);
    } finally {
      inFlight = false;
    }
  }

  document.addEventListener(
    "click",
    function (event) {
      if (bypassIntercept) {
        return;
      }
      const button =
        event.target &&
        event.target.closest &&
        event.target.closest(".auth-wrapper .authorize, button.authorization__btn");
      if (!button) {
        return;
      }
      if (isAlreadyAuthorized() || button.classList.contains("locked")) {
        return;
      }
      if (inFlight) {
        event.preventDefault();
        event.stopPropagation();
        return;
      }
      event.preventDefault();
      event.stopPropagation();
      authorizeFromRefresh(button);
    },
    true
  );
})();
