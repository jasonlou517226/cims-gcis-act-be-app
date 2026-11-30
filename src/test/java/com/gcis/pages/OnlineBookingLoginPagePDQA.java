package com.gcis.pages;

import com.gcis.support.CaptchaOcr;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.WaitUntilState;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Page Object for the DH Online Booking SPA — Families Clinics (Civil
 * Service Eligible Persons) / PDQAS (React, hash routing), LOGIN-ONLY.
 * Highly mirrors {@link OnlineBookingLoginPageStdHS}; only the service
 * selection and routes differ.
 *
 * Target: https://testing.clinical.dh.gov.hk/OnlineBookingWeb/#/PDQAS/login
 * (Non-PRD; reached via the service-selection root route {@code #/login},
 * where the "Families Clinics (Civil Service Eligible Persons)" option
 * routes to the PDQAS login form). PRD1/2/3 run the same SPA on www / www1 /
 * www2.clinical.dh.gov.hk — pass the login URL of the environment with
 * {@code -Dob.loginUrl=...} (see run.ps1 -Env). All post-login routes are
 * derived from the SPA base.
 *
 * Notes:
 * - The SPA is a React app served from a single index.html; real "pages" are
 *   hash routes (e.g. #/PDQAS/login). Navigation therefore means: goto the
 *   base URL with the hash, then wait for the React app to render.
 * - The login form posts to /online-booking-user/loginWithSam with a captcha
 *   (captchaKey + captchaAns). The captcha answer is solved by
 *   {@link #solveCurrentCaptcha(long)}: the ACT/test backend conveniently
 *   echoes the answer in the response (captchaForACT) and it is used
 *   directly; environments without that field fall back to OCR
 *   (Vision/Tesseract via {@link CaptchaOcr}) with retries.
 * - The PDQA smoke ({@code main()}) logs in and then walks the PDQAS pages
 *   in English (home appointment marker → What's New + "Next" → Change
 *   Personal Email Address → Change Password), repeats the walk in
 *   Traditional Chinese ({@code btn_zh-HK}) and Simplified Chinese
 *   ({@code btn_zh-CN}), and finally logs out.
 */
public class OnlineBookingLoginPagePDQA {

    /** Non-PRD login URL (default); override with -Dob.loginUrl for PRD1/2/3. */
    public static final String URL = "https://testing.clinical.dh.gov.hk/OnlineBookingWeb/#/PDQAS/login";

    /** Service-selection option label on the SPA root route {@code #/login}. */
    public static final String FAMILIES_CLINICS_TEXT = "Families Clinics (Civil Service Eligible Persons)";

    private static final String LOGIN_ROUTE_HASH = "#/PDQAS/login";

    /** Post-login hash routes (relative to the SPA base captured by {@link #open()}). */
    public static final String HOME_ROUTE = "#/PDQAS";
    public static final String LATEST_NEWS_ROUTE = HOME_ROUTE + "/latestNews";
    public static final String CHANGE_PROFILE_ROUTE = HOME_ROUTE + "/changeProfile";
    public static final String CHANGE_PASSWORD_ROUTE = HOME_ROUTE + "/changePassword";

    /** English marker texts that prove each page rendered successfully (exact UI copy). */
    public static final String HOME_MARKER_TEXT = "You have the following appointment";
    public static final String CHANGE_PROFILE_MARKER_TEXT = "Change Personal Email Address";
    public static final String CHANGE_PASSWORD_MARKER_TEXT = "Change Password";

    /** Traditional Chinese (zh-HK) marker texts for the same pages. */
    public static final String HOME_MARKER_TEXT_ZH = "你有以下約期";
    public static final String CHANGE_PROFILE_MARKER_TEXT_ZH = "更改個人電郵地址";
    public static final String CHANGE_PASSWORD_MARKER_TEXT_ZH = "更改密碼";

    /** Simplified Chinese (zh-CN) marker texts for the same pages. */
    public static final String HOME_MARKER_TEXT_SC = "你有以下约期";
    public static final String CHANGE_PROFILE_MARKER_TEXT_SC = "更改个人电邮地址";
    public static final String CHANGE_PASSWORD_MARKER_TEXT_SC = "更改密码";

    /** Backend API paths used by the SPA (matched against on-the-wire response URLs). */
    public static final String CAPTCHA_API = "/online-booking-user/generateCaptcha/image";
    public static final String LOGIN_API = "/online-booking-user/loginWithSam";

    /** Backend respCode values observed on the login API. */
    public static final int RESP_OK = 0;
    public static final int RESP_CAPTCHA_FAIL = 113;

    private final Page page;

    /** Login URL of the environment under test, e.g. .../#/PDQAS/login. */
    private final String loginUrl;

    /**
     * Real SPA base (origin + path, no hash) of the environment. Initialised
     * from the login URL and re-captured by {@link #open()} after any entry
     * alias has forwarded to the app.
     */
    private String appBase;

    // Locators (MUI inputs rendered by the React SPA)
    private final Locator usernameInput;
    private final Locator passwordInput;
    private final Locator captchaInput;
    private final Locator loginButton;
    private final Locator reloadCaptchaButton;
    private final Locator familiesClinicsOption;
    private final Locator nextButton;
    private final Locator nextButtonZh;
    private final Locator nextButtonSc;
    private final Locator zhLanguageButton;
    private final Locator scLanguageButton;
    private final Locator logoutTrigger;

    /** A captcha seen on the wire: the image payload plus the test-env answer. */
    private record Captcha(String imageBase64, String actAnswer) {
    }

    /** Latest captcha payloads seen on the wire (image + test-env answer). */
    private final BlockingQueue<Captcha> captchaPayloads = new LinkedBlockingQueue<>();

    /** How long the queue must stay quiet before its newest payload is considered "on screen". */
    private static final long SETTLE_MILLIS = 800;

    /**
     * Minimum OCR agreement (Tesseract preprocessing variants that returned
     * the same text, 1–4) required before an answer is submitted; weaker reads
     * are treated as unreadable and the image is refreshed instead. Measured
     * on 399 labelled test-env captchas: submitting everything is 21% right
     * per submission, requiring 3+ agreeing variants is 42% (wrong submissions
     * per successful login ~3.7 → ~1.4) for only ~2 extra image refreshes.
     * 1 restores "submit any 4-character read". Override with -Docr.minAgree=N.
     */
    private static final int OCR_MIN_AGREE = Math.max(1, Integer.getInteger("ocr.minAgree", 3));

    /** Result of the most recent loginWithSam call (respCode / errMsg from JSON body). */
    private volatile Integer lastLoginRespCode;
    private volatile String lastLoginErrMsg;

    /** Creates the page object for the Non-PRD environment ({@link #URL}). */
    public OnlineBookingLoginPagePDQA(Page page) {
        this(page, URL);
    }

    /** Creates the page object for the environment behind the given login URL. */
    public OnlineBookingLoginPagePDQA(Page page, String loginUrl) {
        this.page = page;
        this.loginUrl = loginUrl;
        this.appBase = trimHash(loginUrl);

        // ID-based XPath locators for the Online Booking SPA login form
        this.usernameInput = page.locator("//*[@id=\"login_name\"]");
        this.passwordInput = page.locator("//*[@id=\"login_password\"]");
        this.captchaInput = page.locator("//*[@id=\"captchaInput\"]");
        this.loginButton = page.locator("//*[@id=\"login_button\"]/span");
        this.reloadCaptchaButton = page.locator("#reloadImage").first();

        // The root #/login route shows a service picker; its labels come from
        // the backend translations, so substring text matching is used.
        // Clicking the card routes to #/PDQAS/login.
        this.familiesClinicsOption = page.getByText(FAMILIES_CLINICS_TEXT).first();

        // What's New "Next" buttons per UI language (MUI buttons carry their
        // label in a child <span>, so accessible-name matching beats ids).
        this.nextButton = page.getByRole(AriaRole.BUTTON,
                new Page.GetByRoleOptions().setName("Next").setExact(true)).first();
        this.nextButtonZh = page.getByRole(AriaRole.BUTTON,
                new Page.GetByRoleOptions().setName("下一頁").setExact(true)).first();
        this.nextButtonSc = page.getByRole(AriaRole.BUTTON,
                new Page.GetByRoleOptions().setName("下一页").setExact(true)).first();
        // The SPA header renders one language button per supported language
        // with a stable id (btn_zh-HK / btn_zh-CN / btn_en); i18next swaps all
        // texts in place on click.
        this.zhLanguageButton = page.locator("#btn_zh-HK");
        this.scLanguageButton = page.locator("#btn_zh-CN");

        // Logout may render as a link or a button, and its label depends on
        // the UI language (Logout / 登出 / 退出).
        this.logoutTrigger = page.locator(
                "button:has-text(\"Logout\"), a:has-text(\"Logout\"),"
                        + " button:has-text(\"登出\"), a:has-text(\"登出\"),"
                        + " button:has-text(\"退出\"), a:has-text(\"退出\")").first();

        // The SPA renders the captcha as an <img> fed by an XHR response; the
        // raw base64 only exists on the network layer, so capture it here.
        // Login results are also read from the wire (respCode) because the SPA
        // renders localized (Chinese) error text that is brittle to match.
        page.onResponse(response -> {
            String url = response.url();
            if (url.contains(CAPTCHA_API)) {
                try {
                    String body = response.text();
                    String base64 = extractCaptchaBase64(body);
                    // The ACT/test backend echoes the answer (captchaForACT);
                    // production-like environments do not — OCR stays the
                    // fallback for those.
                    String act = extractJsonStringField(body, "captchaForACT");
                    if (base64 != null) {
                        captchaPayloads.offer(new Captcha(base64, act));
                    }
                } catch (PlaywrightException ignored) {
                    // body may be unavailable for cached/duplicated responses
                }
            } else if (url.contains(LOGIN_API)) {
                // Kept for debugging only; the authoritative read is
                // submitAndWaitForLoginResponse(), which runs on the test
                // thread where response.text() cannot deadlock.
                System.out.println("[OBPage] loginWithSam response HTTP " + response.status());
            }
        });
    }

    /** Parses an integer JSON field like "respCode":113 from a raw body. */
    private static Integer extractIntField(String body, String field) {
        int i = body.indexOf(field);
        if (i < 0) {
            return null;
        }
        int colon = body.indexOf(":", i + field.length());
        if (colon < 0) {
            return null;
        }
        int start = colon + 1;
        while (start < body.length() && Character.isWhitespace(body.charAt(start))) {
            start++;
        }
        int end = start;
        while (end < body.length() && (Character.isDigit(body.charAt(end)) || body.charAt(end) == '-')) {
            end++;
        }
        try {
            return Integer.valueOf(body.substring(start, end));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Extracts the raw base64 JPEG from a generateCaptcha/image JSON body.
     * The payload is a data URI whose base64 part contains JSON-escaped
     * newlines (\n as two literal chars), which must be unescaped first.
     */
    private static String extractCaptchaBase64(String body) {
        int i = body.indexOf("captchaData");
        if (i < 0) {
            return null;
        }
        int start = body.indexOf("\"", body.indexOf(":", i) + 1) + 1;
        int end = body.indexOf("\"", start);
        if (start <= 0 || end <= start) {
            return null;
        }
        String dataUri = unescapeJson(body.substring(start, end));
        String prefix = "data:image/jpeg;base64,";
        return dataUri.startsWith(prefix) ? dataUri.substring(prefix.length()) : dataUri;
    }

    /** Minimal JSON string unescape for the escapes the captcha API uses. */
    private static String unescapeJson(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(++i);
                switch (next) {
                    case 'n' -> out.append('\n');   // dropped later as whitespace
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case '/' -> out.append('/');
                    case '"' -> out.append('"');
                    case '\\' -> out.append('\\');
                    default -> out.append(next);
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * Extracts a plain (non-escaped) JSON string field like
     * "captchaForACT":"AB12" from a raw body, or null when absent/empty.
     */
    private static String extractJsonStringField(String body, String field) {
        int i = body.indexOf("\"" + field + "\"");
        if (i < 0) {
            return null;
        }
        int start = body.indexOf("\"", body.indexOf(":", i + field.length() + 2) + 1) + 1;
        int end = body.indexOf("\"", start);
        if (start <= 0 || end <= start) {
            return null;
        }
        return body.substring(start, end);
    }

    /** Strips the "#..." fragment so a URL can be re-based onto another hash route. */
    private static String trimHash(String url) {
        int i = url.indexOf('#');
        return i >= 0 ? url.substring(0, i) : url;
    }

    /** Full URL of a hash route in the current environment (e.g. {@code #/PDQAS/latestNews}). */
    public String route(String hashRoute) {
        return appBase + hashRoute;
    }

    /**
     * Opens the SPA through the service-selection root route of the
     * environment: navigates to the base of {@link #loginUrl} with
     * {@code #/login}, clicks the "Families Clinics (Civil Service Eligible
     * Persons)" option and waits for the PDQAS login form to render (the SPA
     * lazy-loads the service's micro-app after the route change). When the
     * picker is absent, the login URL is opened directly. Afterwards the real
     * SPA base is captured for all later routes. Throws when the login form
     * does not appear or the route is not the PDQAS login route.
     */
    public void open() {
        page.navigate(trimHash(loginUrl) + "#/login", new Page.NavigateOptions()
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        // Wait for the SPA to finish bootstrapping and render the service picker
        try {
            page.waitForLoadState(LoadState.NETWORKIDLE,
                    new Page.WaitForLoadStateOptions().setTimeout(15_000));
        } catch (PlaywrightException ignored) {
            // Some analytics/long-poll requests may keep the network busy;
            // the element waits below are the authoritative check.
        }
        try {
            familiesClinicsOption.waitFor(new Locator.WaitForOptions().setTimeout(15_000));
            familiesClinicsOption.click();
        } catch (PlaywrightException noPicker) {
            page.navigate(loginUrl, new Page.NavigateOptions()
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        }
        usernameInput.waitFor(new Locator.WaitForOptions().setTimeout(20_000));
        if (!page.url().contains(LOGIN_ROUTE_HASH)) {
            throw new IllegalStateException("Expected the PDQAS login route after selecting"
                    + " Families Clinics (Civil Service Eligible Persons), but at: " + page.url());
        }
        // Remember where the SPA really lives (an entry alias has forwarded by now).
        appBase = trimHash(page.url());
    }

    public OnlineBookingLoginPagePDQA fillUsername(String username) {
        usernameInput.fill(username);
        return this;
    }

    public OnlineBookingLoginPagePDQA fillPassword(String password) {
        passwordInput.fill(password);
        return this;
    }

    public OnlineBookingLoginPagePDQA fillCaptcha(String answer) {
        captchaInput.fill(answer);
        return this;
    }

    /** Clicks the Login button (will fail captcha unless the answer is correct). */
    public void submit() {
        loginButton.click();
    }

    /**
     * Clicks Login and waits for the loginWithSam response, pumping the
     * Playwright event loop while waiting (unlike a Thread.sleep poll, this
     * lets response listeners run). Returns the raw Response, or throws
     * PlaywrightException on timeout.
     */
    public Response submitAndWaitForLoginResponse(long timeoutMillis) {
        return page.waitForResponse(
                r -> r.url().contains(LOGIN_API),
                new Page.WaitForResponseOptions().setTimeout(timeoutMillis),
                () -> loginButton.click());
    }

    /** respCode field of a loginWithSam JSON body (null when absent). */
    public static Integer respCodeOf(String body) {
        return extractIntField(body, "respCode");
    }

    /** errMsg field of a loginWithSam JSON body (null when absent). */
    public static String errMsgOf(String body) {
        int i = body.indexOf("errMsg");
        if (i < 0) {
            return null;
        }
        int start = body.indexOf("\"", body.indexOf(":", i) + 1) + 1;
        int end = body.indexOf("\"", start);
        return (start > 0 && end > start) ? body.substring(start, end) : null;
    }

    // ---------- Assertion helpers ----------

    public String currentPageTitle() {
        return page.title();
    }

    public String currentUrl() {
        return page.url();
    }

    public boolean isLoginFormVisible() {
        return usernameInput.isVisible() && passwordInput.isVisible()
                && loginButton.isVisible();
    }

    public boolean isCaptchaVisible() {
        return captchaInput.isVisible();
    }

    /** Convenience accessor for request/response debugging in tests. */
    public Page page() {
        return page;
    }

    // ---------- Captcha solving ----------

    /**
     * Waits for the next captcha seen on the network and returns its answer.
     * On the ACT/test backend the answer rides along in the response
     * ({@code captchaForACT}) and is used directly (deterministic, ~100%);
     * otherwise the image is OCR'd (best-effort, see {@link CaptchaOcr}) and
     * the recognized (cleaned, upper-cased) text is returned. Returns
     * {@code null} if no payload arrives or nothing could be read.
     */
    public String solveCurrentCaptcha(long waitMillis) throws InterruptedException {
        Captcha latest = captchaPayloads.poll(waitMillis, TimeUnit.MILLISECONDS);
        if (latest == null) {
            return null;
        }
        // Drain to the latest payload: after a failed login the SPA fetches a
        // new captcha itself, and the test may also click "renew", so several
        // images can be in flight. The image on screen is always the LAST one
        // received — OCR anything older and the answer can never match.
        long deadline = System.currentTimeMillis() + SETTLE_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            Captcha newer = captchaPayloads.poll(
                    deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
            if (newer != null) {
                latest = newer;
                deadline = System.currentTimeMillis() + SETTLE_MILLIS;
            }
        }
        if (latest.actAnswer() != null && !latest.actAnswer().isBlank()) {
            System.out.println("[captcha] using captchaForACT from the test backend: "
                    + latest.actAnswer());
            return latest.actAnswer();
        }
        // OCR fallback (no captchaForACT, e.g. PRD): only hand back a read the
        // preprocessing/PSM passes agree on. A low-consensus guess is reported
        // as unreadable so the caller refreshes the image instead of sending a
        // wrong answer to the backend (a failed login submission).
        CaptchaOcr.Result ocr = CaptchaOcr.solveCleanWithConfidence(latest.imageBase64());
        if (ocr == null) {
            return null;
        }
        if (ocr.agree() != null && ocr.agree() < OCR_MIN_AGREE) {
            System.out.println("[captcha] OCR too weak (" + ocr.agree() + " of 4 preprocessing"
                    + " variants agree, need " + OCR_MIN_AGREE + "), skipping image: " + ocr.text());
            return null;
        }
        return ocr.text();
    }

    /** Clicks "Renew the image" to request a fresh captcha (also consumed by {@link #solveCurrentCaptcha(long)}). */
    public void reloadCaptcha() {
        captchaPayloads.clear();
        reloadCaptchaButton.click();
    }

    /**
     * Waits up to {@code waitMillis} for a loginWithSam response captured on
     * the wire and reports its backend respCode, or {@code null} on timeout.
     * Clear previous result before submitting (see {@link #resetLoginResult()}).
     */
    public Integer waitLoginRespCode(long waitMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + waitMillis;
        while (System.currentTimeMillis() < deadline) {
            if (lastLoginRespCode != null) {
                return lastLoginRespCode;
            }
            Thread.sleep(200);
        }
        return lastLoginRespCode;
    }

    /** errMsg from the last loginWithSam response (may be null). */
    public String lastLoginErrMsg() {
        return lastLoginErrMsg;
    }

    /** Clears the captured login result so the next submit can be awaited. */
    public void resetLoginResult() {
        lastLoginRespCode = null;
        lastLoginErrMsg = null;
    }

    /** True when the SPA navigated away from the login route (i.e. login succeeded). */
    public boolean hasLeftLoginPage() {
        return !page.url().contains(LOGIN_ROUTE_HASH);
    }

    // ---------- Post-login journey (English / 繁體 / 简体中文 / logout) ----------

    /** Waits until the given text is rendered somewhere on the page (throws on timeout). */
    public void waitForText(String text, long timeoutMillis) {
        page.getByText(text).first()
                .waitFor(new Locator.WaitForOptions().setTimeout(timeoutMillis));
    }

    /** True when the given text is currently rendered on the page. */
    public boolean isTextVisible(String text) {
        return page.getByText(text).first().isVisible();
    }

    /** Navigates the SPA to the given hash-route URL (the React app re-renders). */
    public OnlineBookingLoginPagePDQA openRoute(String url) {
        page.navigate(url, new Page.NavigateOptions()
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        return this;
    }

    /** Navigates to the given hash-route URL and waits for its marker text. */
    public OnlineBookingLoginPagePDQA openRouteAndWaitFor(String url, String markerText) {
        openRoute(url);
        waitForText(markerText, 20_000);
        return this;
    }

    /** True when the browser is on the given hash route (ignoring a trailing slash). */
    public boolean isOnRoute(String route) {
        String url = page.url();
        String hash = url.contains("#") ? url.substring(url.indexOf('#') + 1) : "";
        if (hash.endsWith("/")) {
            hash = hash.substring(0, hash.length() - 1);
        }
        return hash.equalsIgnoreCase(route);
    }

    /** Records one journey check; throws (failing the run/test) when it does not hold. */
    private static void journeyCheck(String what, boolean ok) {
        if (!ok) {
            throw new IllegalStateException("Journey check failed: " + what);
        }
        System.out.println("[JOURNEY] ok: " + what);
    }

    /**
     * Switches the UI language to Traditional Chinese by clicking the header
     * language button (stable id {@code btn_zh-HK}, label "繁") and waits for
     * the home page to re-render in Chinese. Call this while on the home route.
     */
    public void switchToTraditionalChinese() {
        zhLanguageButton.click();
        waitForText(HOME_MARKER_TEXT_ZH, 20_000);
    }

    /**
     * Switches the UI language to Simplified Chinese by clicking the header
     * language button (stable id {@code btn_zh-CN}, label "简") and waits for
     * the home page to re-render in Simplified Chinese. Call this while on
     * the home route.
     */
    public void switchToSimplifiedChinese() {
        scLanguageButton.click();
        waitForText(HOME_MARKER_TEXT_SC, 20_000);
    }

    /**
     * Clicks "Logout" and waits for the SPA to return to the login route,
     * falling back to waiting for the login form itself if the URL check
     * times out (e.g. the app logs out via a full reload).
     */
    public void logout() {
        logoutTrigger.click();
        try {
            page.waitForURL(url -> url.toString().contains(LOGIN_ROUTE_HASH),
                    new Page.WaitForURLOptions().setTimeout(20_000));
        } catch (PlaywrightException fallbackToForm) {
            usernameInput.waitFor(new Locator.WaitForOptions().setTimeout(10_000));
        }
    }

    /**
     * One language walk of the PDQA pages (home → What's New + "Next" →
     * change profile → change password), parameterized by the marker texts
     * and the "Next" button of the current UI language. {@code firstStep}
     * numbers the log messages (N = home, N+1 = what's news, N+2 = profile,
     * N+3 = password). Assumes the browser is already on the home route.
     */
    private void languageWalk(String langLabel, int firstStep, String homeMarker,
            String profileMarker, String passwordMarker, Locator nextButton) {
        waitForText(homeMarker, 20_000);
        journeyCheck("step " + firstStep + " (" + langLabel + "): home shows the appointment"
                + " marker (URL: " + page.url() + ")", isOnRoute("/PDQAS"));

        openRoute(route(LATEST_NEWS_ROUTE));
        nextButton.click();
        page.waitForURL(url -> url.toString().contains("#/PDQAS")
                        && !url.toString().contains("latestNews"),
                new Page.WaitForURLOptions().setTimeout(20_000));
        waitForText(homeMarker, 20_000);
        journeyCheck("step " + (firstStep + 1) + " (" + langLabel + "): \"Next\" on what's-new"
                        + " leads back to home with the appointment marker (URL: " + page.url() + ")",
                isOnRoute("/PDQAS"));

        openRouteAndWaitFor(route(CHANGE_PROFILE_ROUTE), profileMarker);
        journeyCheck("step " + (firstStep + 2) + " (" + langLabel + "): change-profile page"
                + " shows its heading (URL: " + page.url() + ")",
                isOnRoute("/PDQAS/changeProfile"));

        openRouteAndWaitFor(route(CHANGE_PASSWORD_ROUTE), passwordMarker);
        journeyCheck("step " + (firstStep + 3) + " (" + langLabel + "): change-password page"
                + " shows its heading (URL: " + page.url() + ")",
                isOnRoute("/PDQAS/changePassword"));
    }

    /**
     * Runs the full PDQA post-login journey and throws
     * {@link IllegalStateException} on the first failed step:
     *
     *   English (steps 1-4):
     *   1. Home (#/PDQAS) — "You have the following appointment"
     *   2. What's New (/latestNews) — press "Next" → home marker again
     *   3. Change Personal Email Address (/changeProfile)
     *   4. Change Password (/changePassword)
     *
     *   Traditional Chinese (steps 5-8): 你有以下約期 / 更改個人電郵地址 /
     *   更改密碼, "下一頁"
     *
     *   Simplified Chinese (steps 9-12): 你有以下约期 / 更改个人电邮地址 /
     *   更改密码, "下一页"
     *
     *  13. Logout — back on the login route
     */
    public void postLoginJourney() {
        // English walk: the SPA lands on home right after login.
        languageWalk("EN", 1, HOME_MARKER_TEXT, CHANGE_PROFILE_MARKER_TEXT,
                CHANGE_PASSWORD_MARKER_TEXT, nextButton);

        openRoute(route(HOME_ROUTE));
        switchToTraditionalChinese();
        languageWalk("繁體", 5, HOME_MARKER_TEXT_ZH, CHANGE_PROFILE_MARKER_TEXT_ZH,
                CHANGE_PASSWORD_MARKER_TEXT_ZH, nextButtonZh);

        openRoute(route(HOME_ROUTE));
        switchToSimplifiedChinese();
        languageWalk("简体", 9, HOME_MARKER_TEXT_SC, CHANGE_PROFILE_MARKER_TEXT_SC,
                CHANGE_PASSWORD_MARKER_TEXT_SC, nextButtonSc);

        logout();
        journeyCheck("step 13: back on the PDQAS login route after logout (URL: "
                + page.url() + ")", page.url().contains(LOGIN_ROUTE_HASH));
    }

    // ---------- Standalone local runner ----------

    /**
     * Local smoke run of the PDQA login + journey — no JUnit required.
     * Launches Chromium, opens the service-selection root route
     * ({@code #/login}), selects "Families Clinics (Civil Service Eligible
     * Persons)", logs in with a real account (captcha solved via
     * {@link #solveCurrentCaptcha(long)}, retrying like
     * {@code OnlineBookingOcrLoginTest}), then walks the PDQAS pages in
     * English (steps 1-4), Traditional Chinese (steps 5-8) and Simplified
     * Chinese (steps 9-12), and finally logs out (step 13, see
     * {@link #postLoginJourney()}).
     *
     * Credentials (never hard-code secrets): -Dob.login=... -Dob.password=...
     * or PDQA_LOGIN / PDQA_PASSWORD env vars; the run aborts when they are
     * absent. ({@code run.ps1 pdqa} wires the built-in test account in.)
     * Environment: -Dob.loginUrl=... selects the login URL under test
     * (default Non-PRD {@link #URL}; run.ps1 -Env PRD1/PRD2/PRD3 sets it).
     *
     * Run with Maven exec (test scope includes this class):
     *   mvn test-compile exec:java \
     *       -Dexec.mainClass=com.gcis.pages.OnlineBookingLoginPagePDQA \
     *       -Dexec.classpathScope=test
     * or simply run {@code main()} from the IDE. Flags mirror TestBase:
     * {@code -Dheaded=true} (fullscreen browser), {@code -Dslowmo=true},
     * {@code -Dslowmo.ms=N}, {@code -Dob.attempts=N} (captcha budget).
     * Exits 0 when every check passes, 1 otherwise.
     */
    public static void main(String[] args) {
        boolean headless = !"true".equalsIgnoreCase(System.getProperty("headed", "false"));
        boolean slowMo = "true".equalsIgnoreCase(System.getProperty("slowmo", "false"));

        String login = firstNonBlank(System.getProperty("ob.login"), System.getenv("PDQA_LOGIN"));
        String password = firstNonBlank(System.getProperty("ob.password"), System.getenv("PDQA_PASSWORD"));
        // Environment under test: Non-PRD by default, PRD1/2/3 via -Dob.loginUrl (run.ps1 -Env).
        String loginUrl = System.getProperty("ob.loginUrl", URL);
        System.out.println("[SMOKE] environment login URL: " + loginUrl);
        if (login == null || password == null) {
            System.out.println("[SMOKE] FAILED: the login-only run needs real credentials — set"
                    + " -Dob.login/-Dob.password or PDQA_LOGIN/PDQA_PASSWORD env vars");
            System.exit(2);
        }

        try (Playwright playwright = Playwright.create()) {
            BrowserType.LaunchOptions options = new BrowserType.LaunchOptions().setHeadless(headless);
            if (slowMo) {
                options.setSlowMo(Integer.getInteger("slowmo.ms", 2_000));
            }
            if (!headless) {
                // Watch mode: open the browser window in full screen for easy viewing.
                options.setArgs(List.of("--start-fullscreen"));
            }
            Browser browser = playwright.chromium().launch(options);
            // Government site with self-signed/odd certificates; ignore HTTPS errors.
            BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions().setIgnoreHTTPSErrors(true));
            Page page = context.newPage();
            page.setDefaultTimeout(30_000);

            try {
                OnlineBookingLoginPagePDQA loginPage = new OnlineBookingLoginPagePDQA(page, loginUrl);
                loginPage.open();

                check("login form is visible", loginPage.isLoginFormVisible());
                check("captcha input is visible", loginPage.isCaptchaVisible());

                // ---- Login (captcha retry loop, mirrors OnlineBookingOcrLoginTest) ----
                // Two budgets: captcha images read (cheap — a weak OCR read just
                // refreshes the image) and login submissions sent (each wrong one
                // is a failed login on the backend, so only confident reads go out).
                final int maxAttempts = Integer.getInteger("ob.attempts", 10);
                final int maxReads = Integer.getInteger("ob.reads", 60);
                boolean accepted = false;
                String failure = null;
                int attempt = 0;
                int reads = 0;
                while (!accepted && attempt < maxAttempts && reads < maxReads) {
                    String answer = loginPage.solveCurrentCaptcha(20_000);
                    reads++;
                    if (answer == null || answer.length() != 4) {
                        System.out.println("read " + reads + "/" + maxReads + ": captcha unreadable"
                                + (answer == null ? "" : " [" + answer + "]") + ", renewing image");
                        loginPage.reloadCaptcha();
                        continue;
                    }
                    attempt++;
                    System.out.println("attempt " + attempt + "/" + maxAttempts + " (read " + reads
                            + "): captcha answer = " + answer);
                    // Re-fill credentials every time: the SPA clears the form
                    // after a failed login attempt.
                    loginPage.fillUsername(login);
                    loginPage.fillPassword(password);
                    loginPage.fillCaptcha(answer);

                    Response resp;
                    try {
                        resp = loginPage.submitAndWaitForLoginResponse(20_000);
                    } catch (PlaywrightException timeout) {
                        if (loginPage.hasLeftLoginPage()) {
                            accepted = true;
                            break;
                        }
                        loginPage.reloadCaptcha();
                        continue;
                    }

                    String body = resp.text();
                    Integer respCode = OnlineBookingLoginPagePDQA.respCodeOf(body);
                    System.out.println("attempt " + attempt + ": respCode=" + respCode);
                    if (respCode == null) {
                        accepted = loginPage.hasLeftLoginPage();
                        if (!accepted) {
                            loginPage.reloadCaptcha();
                        }
                        continue;
                    }
                    if (respCode == RESP_CAPTCHA_FAIL) {
                        // The SPA auto-fetches a fresh captcha after 113; just retry.
                        continue;
                    }
                    if (respCode == RESP_OK) {
                        accepted = loginPage.hasLeftLoginPage();
                        if (!accepted) {
                            loginPage.page().waitForTimeout(3_000);
                            accepted = loginPage.hasLeftLoginPage();
                            if (!accepted) {
                                failure = "respCode 0 but still on the login route";
                            }
                        }
                        break;
                    }
                    // Captcha was right, backend rejected the credentials.
                    failure = "backend rejected login (" + errMsgOf(body) + ")";
                    break;
                }
                if (!accepted && failure == null) {
                    failure = reads >= maxReads
                            ? "no confident captcha read within " + maxReads + " images"
                            : "gave up after " + attempt + " submissions";
                }
                check("login accepted (submissions=" + attempt + "/" + maxAttempts
                        + ", images read=" + reads + "/" + maxReads
                        + (failure == null ? "" : "; " + failure) + ")", accepted);

                // ---- Post-login journey: English/繁體/简体 walks + logout ----
                loginPage.postLoginJourney();

                System.out.println("[SMOKE] OK — PDQA journey passed: login → home → what's new"
                        + " (Next → home) → change profile → change password → 繁體 (你有以下約期,"
                        + " 下一頁, 更改個人電郵地址, 更改密碼) → 简体 (你有以下约期, 下一页,"
                        + " 更改个人电邮地址, 更改密码) → logout");
            } finally {
                context.close();
                browser.close();
            }
        } catch (Exception e) {
            System.out.println("[SMOKE] FAILED: " + e);
            System.exit(1);
        }
    }

    /** First non-blank value, or null when all are blank (env-var friendly). */
    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return (b != null && !b.isBlank()) ? b : null;
    }

    /** Records one smoke check; throws (failing the run) when it does not hold. */
    private static void check(String what, boolean ok) {
        if (!ok) {
            throw new IllegalStateException("Check failed: " + what);
        }
        System.out.println("[SMOKE] ok: " + what);
    }
}
