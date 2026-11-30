package com.gcis.tests;

import com.gcis.pages.OnlineBookingLoginPage;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Response;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full automated login against the Online Booking SPA (via the
 * service-selection root route — "Child Health Service" → FHS-CH login),
 * followed by the post-login journey (English walk → Traditional Chinese
 * walk → Simplified Chinese walk → logout; see
 * {@link OnlineBookingLoginPage#postLoginJourney()}).
 *
 * The captcha is solved with OCR (macOS Vision or tesseract — see
 * {@link com.gcis.support.CaptchaOcr}). On the test environment the backend
 * echoes the answer (captchaForACT) and OCR is never needed; elsewhere only
 * OCR reads the preprocessing variants agree on are submitted (see
 * {@code ocr.minAgree}). Budgets: -Dob.attempts=N login submissions
 * (default 10) within -Dob.reads=N captcha images (default 60).
 *
 * Credentials come from system properties or environment variables
 * (never hard-code secrets):
 *   -Dob.login=...  -Dob.password=...   or   OB_LOGIN / OB_PASSWORD env vars
 * When credentials are absent the test is skipped.
 *
 * Typical run (see run.ps1): .\run.ps1 ocr -H -S
 */
class OnlineBookingOcrLoginTest extends TestBase {

    /** First non-blank value, or null when all are blank (env-var friendly). */
    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return (b != null && !b.isBlank()) ? b : null;
    }

    private OnlineBookingLoginPage loginPage;

    @Override
    @org.junit.jupiter.api.BeforeEach
    public void setUp() {
        super.setUp();
        // Environment under test: Non-PRD by default, PRD1/2/3 via -Dob.loginUrl (run.ps1 -Env).
        loginPage = new OnlineBookingLoginPage(page,
                System.getProperty("ob.loginUrl", OnlineBookingLoginPage.URL));
    }

    @Test
    @DisplayName("OCR-solved captcha lets a valid user log in, then walk the FHS-CH journey")
    @Timeout(value = 600)
    void loginWithOcrCaptcha() throws InterruptedException {
        String login = firstNonBlank(System.getProperty("ob.login"), System.getenv("OB_LOGIN"));
        String password = firstNonBlank(System.getProperty("ob.password"), System.getenv("OB_PASSWORD"));
        Assumptions.assumeTrue(login != null && password != null,
                "Set -Dob.login/-Dob.password or OB_LOGIN/OB_PASSWORD env vars to run this test");

        loginPage.open();
        loginPage.fillUsername(login);
        loginPage.fillPassword(password);

        // Two budgets: captcha images read (cheap — a weak OCR read just
        // refreshes the image; -Dob.reads=N, default 60) and login submissions
        // sent (-Dob.attempts=N, default 10). OCR is noisy, so only reads the
        // preprocessing variants agree on are submitted.
        final int maxAttempts = Integer.getInteger("ob.attempts", 10);
        final int maxReads = Integer.getInteger("ob.reads", 60);
        String lastCaptcha = null;
        String lastErrMsg = null;
        Integer lastRespCode = null;
        boolean accepted = false;
        int attempt = 0;
        int reads = 0;

        while (!accepted && attempt < maxAttempts && reads < maxReads) {
            // Wait for the captcha image captured on the wire and OCR it.
            String answer = loginPage.solveCurrentCaptcha(20_000);
            reads++;
            if (answer == null || answer.length() != 4) {
                System.out.println("read " + reads + "/" + maxReads + ": OCR unreadable"
                        + (answer == null ? "" : " [" + answer + "]") + ", renewing image");
                loginPage.reloadCaptcha();
                continue;
            }
            attempt++;
            lastCaptcha = answer;
            System.out.println("attempt " + attempt + "/" + maxAttempts + " (read " + reads
                    + "): captcha answer = " + answer);
            // Re-fill credentials every time: the SPA clears the form after a
            // failed login, and client-side validation would silently block
            // the submit if a required field became empty.
            loginPage.fillUsername(login);
            loginPage.fillPassword(password);
            loginPage.fillCaptcha(answer);

            // Click Login and read the loginWithSam verdict from the wire.
            // waitForResponse keeps the Playwright event loop pumping while
            // waiting, so the response body can be read on the test thread.
            Response resp;
            try {
                resp = loginPage.submitAndWaitForLoginResponse(20_000);
            } catch (PlaywrightException timeout) {
                if (loginPage.hasLeftLoginPage()) {
                    accepted = true;
                    break;
                }
                System.out.println("attempt " + attempt + ": no login response ("
                        + timeout.getClass().getSimpleName() + ": "
                        + String.valueOf(timeout.getMessage()).split("\n")[0] + "), retrying");
                loginPage.reloadCaptcha();
                continue;
            }

            String body = resp.text();
            Integer respCode = OnlineBookingLoginPage.respCodeOf(body);
            lastRespCode = respCode;
            System.out.println("attempt " + attempt + ": respCode=" + respCode
                    + " body=" + body);

            if (respCode == null) {
                if (loginPage.hasLeftLoginPage()) {
                    accepted = true;
                    break;
                }
                loginPage.reloadCaptcha();
                continue;
            }
            if (respCode == OnlineBookingLoginPage.RESP_CAPTCHA_FAIL) {
                // The SPA auto-fetches a fresh captcha after 113 (observed on
                // the wire); do NOT click "renew" here as well — a second
                // concurrent fetch would race with the one already in flight.
                System.out.println("attempt " + attempt + ": captcha rejected (113); "
                        + "SPA refreshes the image, retrying");
                continue;
            }
            if (respCode == OnlineBookingLoginPage.RESP_OK) {
                accepted = loginPage.hasLeftLoginPage();
                if (accepted) {
                    break;
                }
                // respCode 0 but still on the login route: give the SPA a
                // moment to finish routing before declaring failure.
                loginPage.page().waitForTimeout(3_000);
                accepted = loginPage.hasLeftLoginPage();
                break;
            }
            // respCode 100 or other error: captcha was RIGHT, backend
            // rejected the credentials — surface it and stop retrying.
            lastErrMsg = OnlineBookingLoginPage.errMsgOf(body);
            System.out.println("attempt " + attempt + ": captcha accepted; backend rejected login ("
                    + lastErrMsg + ")");
            break;
        }

        assertTrue(accepted, "Login should succeed (submissions=" + attempt + "/" + maxAttempts
                + ", images read=" + reads + "/" + maxReads
                + "; last answer: " + lastCaptcha + ", last respCode: " + lastRespCode
                + ", last errMsg: " + lastErrMsg + ")");
        System.out.println("LOGIN OK, now at: " + loginPage.currentUrl());

        // Post-login journey: English walk (steps 1-5), Traditional Chinese
        // walk (steps 6-10), Simplified Chinese walk (steps 11-15), logout
        // (step 16). Throws IllegalStateException (failing this test) on the
        // first step whose marker/route is wrong.
        loginPage.postLoginJourney();
    }
}