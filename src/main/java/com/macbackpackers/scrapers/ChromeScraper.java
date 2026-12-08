
package com.macbackpackers.scrapers;

import com.macbackpackers.dao.WordPressDAO;
import com.macbackpackers.exceptions.MissingUserDataException;
import com.macbackpackers.exceptions.UnrecoverableFault;
import com.macbackpackers.services.AuthenticationService;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.htmlunit.WebClient;
import org.openqa.selenium.By;
import org.openqa.selenium.Cookie;
import org.openqa.selenium.ElementNotInteractableException;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.support.ui.WebDriverWait;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import java.net.URLDecoder;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

import static org.openqa.selenium.support.ui.ExpectedConditions.or;
import static org.openqa.selenium.support.ui.ExpectedConditions.presenceOfElementLocated;
import static org.openqa.selenium.support.ui.ExpectedConditions.stalenessOf;

@Component
public class ChromeScraper {

    private final Logger LOGGER = LoggerFactory.getLogger( getClass() );

    @Value( "${chromescraper.maxwait.seconds:30}" )
    private int MAX_WAIT_SECONDS;

    @Autowired
    private GenericObjectPool<WebDriver> driverFactory;

    @Autowired
    private AuthenticationService authService;

    @Autowired
    private ApplicationContext appContext;

    @Autowired
    private WordPressDAO dao;

    @Autowired
    private CloudbedsJsonRequestFactory jsonRequestFactory;

    class AutocloseableWebDriver implements AutoCloseable {

        private WebDriver driver;
        private WebDriverWait wait;

        public AutocloseableWebDriver() throws Exception {
            this.driver = driverFactory.borrowObject();
            this.wait = new WebDriverWait(driver, Duration.ofSeconds( MAX_WAIT_SECONDS ));
        }

        public WebDriver getDriver() {
            return this.driver;
        }

        public WebDriverWait getDriverWait() {
            return this.wait;
        }

        @Override
        public void close() throws Exception {
            driverFactory.returnObject(this.driver);
        }
    }

    /**
     * After password, Okta OIE may show select-authenticator-authenticate ({@code POST /idp/idx/challenge}
     * with {@code authenticator.id}), or it may default to email verification with a
     * {@code data-se="switchAuthenticator"} link. Always choose Google Authenticator when possible.
     */
    private void logOktaMfaPageState( WebDriver driver, String context ) {
        LOGGER.info( "Okta MFA diagnostics ({}): url={}, title={}",
                context, driver.getCurrentUrl(), driver.getTitle() );
        JavascriptExecutor js = (JavascriptExecutor) driver;
        LOGGER.info(
                "Okta MFA DOM counts: authenticatorRows={}, googleOtp={}, switchAuthenticator={}, passcodeInputs={}, gen3AuthButtons={}",
                js.executeScript( "return document.querySelectorAll('.authenticator-row').length" ),
                js.executeScript( "return document.querySelectorAll('[data-se=\"google_otp\"]').length" ),
                js.executeScript( "return document.querySelectorAll('[data-se=\"switchAuthenticator\"]').length" ),
                js.executeScript( "return document.querySelectorAll('input[name=\"credentials.passcode\"]').length" ),
                js.executeScript( "return document.querySelectorAll('[data-se=\"authenticator-button\"]').length" ) );
        @SuppressWarnings( "unchecked" )
        List<String> dataSe = (List<String>) js.executeScript(
                "return Array.from(document.querySelectorAll('[data-se]')).slice(0, 40)"
                        + ".map(e => e.getAttribute('data-se'));" );
        LOGGER.info( "Okta MFA data-se attributes (first 40): {}", dataSe );
        @SuppressWarnings( "unchecked" )
        List<String> labels = (List<String>) js.executeScript(
                "return Array.from(document.querySelectorAll('.authenticator-label'))"
                        + ".map(e => (e.textContent || '').trim()).filter(Boolean);" );
        if ( !labels.isEmpty() ) {
            LOGGER.info( "Okta authenticator labels: {}", labels );
        }
    }

    private boolean tryClick( WebDriver driver, WebElement element ) {
        try {
            if ( !element.isEnabled() ) {
                return false;
            }
            try {
                element.click();
            }
            catch ( ElementNotInteractableException e ) {
                ( (JavascriptExecutor) driver ).executeScript( "arguments[0].click();", element );
            }
            return true;
        }
        catch ( Exception e ) {
            return false;
        }
    }

    private void clickIfPresent( WebDriver driver, By locator, String description ) {
        List<WebElement> elements = driver.findElements( locator );
        if ( !elements.isEmpty() && tryClick( driver, elements.get( 0 ) ) ) {
            LOGGER.info( "Clicked {}", description );
        }
    }

    private void clickOktaGoogleAuthenticatorIfShown( WebDriver driver ) {
        logOktaMfaPageState( driver, "before MFA selection" );

        // Email may be pre-selected; use the footer link to reach the authenticator picker.
        clickIfPresent( driver, By.cssSelector( "[data-se='switchAuthenticator']" ), "switch authenticator link" );

        // Okta Gen2 uses <a class="button select-factor">, not <button>.
        By[] locators = {
                By.cssSelector( "[data-se='google_otp'] .select-factor" ),
                By.cssSelector( "[data-se='google_otp'] .button" ),
                By.cssSelector( ".authenticator-button[data-se='google_otp'] .button" ),
                By.xpath( "//div[contains(@class,'authenticator-row')][.//*[contains(.,'Google Authenticator')]]//*[contains(@class,'select-factor')]" ),
                By.xpath( "//div[contains(@class,'authenticator-row')][.//*[contains(.,'Google Authenticator')]]//a[contains(@class,'button')]" ),
                By.cssSelector( "button[data-se='authenticator-button'][aria-label*='Google Authenticator' i]" ),
                By.xpath( "//a[@data-se='factor-option'][.//*[contains(.,'Google Authenticator')]]" ),
        };

        WebDriverWait shortWait = new WebDriverWait( driver, Duration.ofSeconds( 30 ) );
        try {
            shortWait.until( d -> {
                for ( By locator : locators ) {
                    for ( WebElement element : d.findElements( locator ) ) {
                        if ( tryClick( d, element ) ) {
                            return true;
                        }
                    }
                }
                return false;
            } );
            LOGGER.info( "Selected Google Authenticator from MFA method picker" );
            logOktaMfaPageState( driver, "after Google Authenticator selection" );
        }
        catch ( org.openqa.selenium.TimeoutException e ) {
            logOktaMfaPageState( driver, "MFA picker not found" );
            LOGGER.info( "MFA method picker not shown; continuing to verification code step" );
        }
    }

    private void waitForPostPasswordMfaStep( WebDriver driver ) {
        WebDriverWait postPasswordWait = new WebDriverWait( driver, Duration.ofSeconds( 60 ) );
        postPasswordWait.until( or(
                presenceOfElementLocated( By.cssSelector( ".authenticator-list, .authenticator-row" ) ),
                presenceOfElementLocated( By.cssSelector( "[data-se='google_otp']" ) ),
                presenceOfElementLocated( By.cssSelector( "[data-se='switchAuthenticator']" ) ),
                presenceOfElementLocated( By.cssSelector( "[data-se='authenticator-button']" ) ),
                presenceOfElementLocated(
                        By.xpath( "//input[@name='credentials.passcode' and not(@type='password')]" ) ) ) );
    }

    private String oktaMfaErrorText( WebDriver driver ) {
        List<WebElement> errors = driver.findElements( By.cssSelector(
                ".o-form-error-container, .okta-form-infobox-error, .infobox-error, [role='alert']" ) );
        return errors.stream()
                .map( e -> StringUtils.trimToEmpty( e.getText() ) )
                .filter( StringUtils::isNotBlank )
                .distinct()
                .collect( Collectors.joining( " | " ) );
    }

    private boolean hasOktaMfaError( WebDriver driver ) {
        String text = oktaMfaErrorText( driver ).toLowerCase();
        return text.contains( "doesn't match" )
                || text.contains( "does not match" )
                || text.contains( "we found some errors" )
                || text.contains( "invalid code" )
                || text.contains( "unable to sign in" );
    }

    /**
     * Enter and submit the Okta MFA code. Retries once with a freshly generated TOTP on mismatch.
     */
    private void submitOktaMfaCode( WebDriver driver, WebDriverWait wait, By totpInput,
            boolean useTotp, String initialTotp ) throws Exception {
        String code = initialTotp;
        for ( int attempt = 1 ; attempt <= 2 ; attempt++ ) {
            if ( useTotp ) {
                if ( attempt > 1 || StringUtils.isBlank( code ) ) {
                    code = authService.fetchCloudbedsGoogleAuth2faCode();
                }
                if ( StringUtils.isBlank( code ) ) {
                    throw new MissingUserDataException( "Missing Cloudbeds Google Authenticator TOTP" );
                }
                LOGGER.info( "Attempting TOTP verification (attempt {}): {}", attempt, code );
            }
            else {
                LOGGER.info( "Attempting email/SMS verification (attempt {})", attempt );
                code = authService.fetchCloudbeds2FACode(
                        appContext.getBean( "webClientForCloudbeds", WebClient.class ) );
            }

            WebElement scaCode = driver.findElement( totpInput );
            scaCode.clear();
            scaCode.sendKeys( code );

            WebElement nextButton = driver.findElement( By.cssSelector(
                    "input[type='submit'].button-primary, button[type='submit'].button-primary" ) );
            nextButton.click();

            try {
                wait.until( d -> isPostLoginDestination( d ) || hasOktaMfaError( d ) );
            }
            catch ( org.openqa.selenium.TimeoutException e ) {
                LOGGER.error( "Timed out after MFA submit. url={}, title={}, errors={}",
                        driver.getCurrentUrl(), driver.getTitle(), oktaMfaErrorText( driver ) );
                logOktaMfaPageState( driver, "after MFA submit" );
                throw e;
            }

            if ( isPostLoginDestination( driver ) ) {
                LOGGER.info( "After MFA submit, URL is {}", driver.getCurrentUrl() );
                return;
            }

            String errors = oktaMfaErrorText( driver );
            LOGGER.warn( "Okta MFA rejected code on attempt {}: {}", attempt, errors );
            if ( attempt == 2 || false == useTotp ) {
                logOktaMfaPageState( driver, "MFA code rejected" );
                throw new UnrecoverableFault( "Cloudbeds Okta MFA failed: " + errors );
            }
            // Brief pause so the next TOTP window can roll if we hit a boundary.
            Thread.sleep( 1500 );
        }
    }

    /** Already past login: single-property dashboard, multi-property picker, or property links. */
    private boolean isAlreadyAuthenticated( WebDriver driver ) {
        String url = driver.getCurrentUrl();
        return url.contains( "/connect/" )
                || url.contains( "/manage" )
                || !driver.findElements( By.cssSelector( "a.property-id" ) ).isEmpty();
    }

    private boolean isOnManagePage( WebDriver driver ) {
        return driver.getCurrentUrl().contains( "/manage" );
    }

    private boolean isOnMultiPropertyPicker( WebDriver driver ) {
        return !driver.findElements( By.cssSelector( "a.property-id" ) ).isEmpty();
    }

    private boolean isPostLoginDestination( WebDriver driver ) {
        return isOnManagePage( driver )
                || isOnMultiPropertyPicker( driver )
                || driver.getCurrentUrl().contains( "/connect/" )
                || isDashboardReady( driver );
    }

    private boolean isClassicDashboardReady( WebDriver driver ) {
        return !driver.findElements( By.id( "tab_arrivals-today" ) ).isEmpty();
    }

    private boolean isNewDashboardReady( WebDriver driver ) {
        if ( false == driver.getCurrentUrl().contains( "/connect/" ) ) {
            return false;
        }
        JavascriptExecutor js = (JavascriptExecutor) driver;
        Boolean hasDataApp = (Boolean) js.executeScript(
                "return document.body != null && document.body.hasAttribute('data-app');" );
        if ( Boolean.TRUE.equals( hasDataApp ) ) {
            return true;
        }
        // New SPA shell sets APP_ROOT_ENV in the initial HTML; require it so a blank mid-navigation
        // /connect/ URL is not treated as ready before the shell arrives.
        Boolean hasAppRoot = (Boolean) js.executeScript(
                "return !!(window.APP_ROOT_ENV && window.APP_ROOT_ENV.PROPERTY_ID);" );
        if ( false == Boolean.TRUE.equals( hasAppRoot ) ) {
            return false;
        }
        List<WebElement> loader = driver.findElements( By.id( "appLoadIndicator" ) );
        return loader.isEmpty() || false == loader.get( 0 ).isDisplayed();
    }

    private boolean isDashboardReady( WebDriver driver ) {
        return isClassicDashboardReady( driver ) || isNewDashboardReady( driver );
    }

    private String cloudbedsOrigin( WebDriver driver ) {
        String url = driver.getCurrentUrl();
        int scheme = url.indexOf( "://" );
        if ( scheme < 0 ) {
            throw new UnrecoverableFault( "Cannot derive Cloudbeds origin from URL: " + url );
        }
        int pathStart = url.indexOf( '/', scheme + 3 );
        return pathStart < 0 ? url : url.substring( 0, pathStart );
    }

    /**
     * Multi-property accounts land on /manage. Open the configured property in the same tab
     * (avoids target=_blank window handling). Prefer the picker link when present; otherwise
     * navigate to {@code {origin}/connect/{propertyId}}.
     */
    private void openConfiguredPropertyIfNeeded( WebDriver driver, WebDriverWait wait ) {
        try {
            wait.until( this::isPostLoginDestination );
        }
        catch ( org.openqa.selenium.TimeoutException e ) {
            LOGGER.error( "Timed out waiting for /manage or /connect after login. url={}, title={}",
                    driver.getCurrentUrl(), driver.getTitle() );
            logOktaMfaPageState( driver, "stuck before property picker/dashboard" );
            throw e;
        }

        if ( false == isOnManagePage( driver ) && false == isOnMultiPropertyPicker( driver ) ) {
            return;
        }

        String propertyId = jsonRequestFactory.getPropertyId();
        LOGGER.info( "Multi-property picker detected (url={}); opening property {}",
                driver.getCurrentUrl(), propertyId );

        String href = null;
        List<WebElement> links = driver.findElements(
                By.cssSelector( "a.property-id[data-prop='" + propertyId + "']" ) );
        if ( !links.isEmpty() ) {
            href = links.get( 0 ).getAttribute( "href" );
        }
        if ( StringUtils.isBlank( href ) ) {
            href = cloudbedsOrigin( driver ) + "/connect/" + propertyId;
            LOGGER.info( "Property link not found for id {}; navigating directly to {}", propertyId, href );
        }
        driver.get( href );
        LOGGER.info( "Opened property dashboard URL {}", driver.getCurrentUrl() );
    }

    private void saveCloudbedsSession( WebDriver driver, String propertyId ) throws Exception {
        Cookie hc = driver.manage().getCookieNamed( "hotel_name" );
        if ( hc == null ) {
            try {
                new WebDriverWait( driver, Duration.ofSeconds( 10 ) )
                        .until( d -> d.manage().getCookieNamed( "hotel_name" ) != null );
                hc = driver.manage().getCookieNamed( "hotel_name" );
            }
            catch ( org.openqa.selenium.TimeoutException e ) {
                // New dashboard may not set the legacy hotel_name cookie.
            }
        }
        if ( hc != null ) {
            LOGGER.info( "PROPERTY NAME is: " + URLDecoder.decode( hc.getValue(), "UTF-8" ) );
        }
        else {
            String url = driver.getCurrentUrl();
            boolean onConfiguredProperty = url.contains( "/connect/" + propertyId );
            boolean hasCookies = false == driver.manage().getCookies().isEmpty();
            if ( onConfiguredProperty && hasCookies ) {
                LOGGER.warn( "hotel_name cookie not set after dashboard load on {}; saving session anyway", url );
            }
            else {
                LOGGER.info( "Hostel cookie not set? Currently on " + url );
                throw new UnrecoverableFault( "Failed login. Hostel cookie not set." );
            }
        }

        jsonRequestFactory.setCookies(
                driver.manage().getCookies().stream()
                        .map( c -> c.getName() + "=" + c.getValue() )
                        .collect( Collectors.joining( ";" ) ) );
        jsonRequestFactory.setUserAgent(
                (String) ( (JavascriptExecutor) driver ).executeScript( "return navigator.userAgent;" ) );
    }

    public synchronized void loginToCloudbedsAndSaveSession() throws Exception {

        String username = dao.getOption( "hbo_cloudbeds_username" );
        String password = dao.getOption( "hbo_cloudbeds_password" );

        if ( username == null || password == null ) {
            throw new MissingUserDataException( "Missing username/password" );
        }

        try ( AutocloseableWebDriver driverFactory = new AutocloseableWebDriver() ) {
            WebDriver driver = driverFactory.getDriver();
            WebDriverWait wait = driverFactory.getDriverWait();

            // we need to navigate first before loading the cookies for that domain
            driver.get( "https://hotels.cloudbeds.com/auth/login" );
            LOGGER.info( "Current URL is " + driver.getCurrentUrl() );
            // Already logged in may redirect to /connect/{id} or multi-property /manage
            if ( false == isAlreadyAuthenticated( driver ) ) {
                LOGGER.info( "Current URL is " + driver.getCurrentUrl() );
                // 1) Cloudbeds login page: HAR POST /auth/verify_mfa { email } — field id="email", then submit button
                wait.until( presenceOfElementLocated( By.id( "email" ) ) );
                driver.findElement( By.id( "email" ) ).sendKeys( username );
                WebElement cloudbedsSubmit = driver.findElement( By.xpath( "//button[@type='submit']" ) );
                cloudbedsSubmit.click();

                // 2) Okta hosted sign-in: may show identifier again (JSON field "identifier" on POST /idp/idx/identify), or go straight to password
                wait.until( or(
                        presenceOfElementLocated( By.name( "identifier" ) ),
                        presenceOfElementLocated( By.cssSelector( "input[name='credentials.passcode'][type='password']" ) ) ) );

                List<WebElement> oktaIdentifier = driver.findElements( By.name( "identifier" ) );
                if ( !oktaIdentifier.isEmpty() && oktaIdentifier.get( 0 ).isDisplayed() ) {
                    oktaIdentifier.get( 0 ).clear();
                    oktaIdentifier.get( 0 ).sendKeys( username );
                    WebElement oktaNext = driver.findElement( By.cssSelector(
                            "input[type='submit'].button-primary, button[type='submit'].button-primary" ) );
                    oktaNext.click();
                }

                wait.until( presenceOfElementLocated( By.cssSelector( "input[name='credentials.passcode'][type='password']" ) ) );
                WebElement passwordInput = driver.findElement( By.cssSelector( "input[name='credentials.passcode'][type='password']" ) );
                passwordInput.sendKeys( password );

                List<WebElement> rememberCheckboxes = driver.findElements( By.cssSelector( "input[type='checkbox'][name='remember']" ) );
                if ( !rememberCheckboxes.isEmpty() ) {
                    rememberCheckboxes.get( 0 ).click();
                }

                WebElement nextButton = driver.findElement( By.cssSelector(
                        "input[type='submit'].button-primary, button[type='submit'].button-primary" ) );
                nextButton.click();

                wait.until( stalenessOf( nextButton ) );
                LOGGER.info( "After password submit, URL is {}", driver.getCurrentUrl() );

                if ( false == isAlreadyAuthenticated( driver ) ) {
                    try {
                        waitForPostPasswordMfaStep( driver );
                    }
                    catch ( org.openqa.selenium.TimeoutException e ) {
                        logOktaMfaPageState( driver, "post-password MFA step did not appear within 60s" );
                    }

                    clickOktaGoogleAuthenticatorIfShown( driver );

                    // MFA code: POST /idp/idx/challenge/answer with credentials.passcode (TOTP or email OTP)
                    By totpInput = By.xpath( "//input[@name='credentials.passcode' and not(@type='password')]" );
                    try {
                        wait.until( presenceOfElementLocated( totpInput ) );
                    }
                    catch ( org.openqa.selenium.TimeoutException e ) {
                        logOktaMfaPageState( driver, "TOTP input not found after MFA selection" );
                        throw e;
                    }

                    // Fetch TOTP only after the challenge form is ready so the code is as fresh as possible.
                    String googleAuth2faCode = authService.fetchCloudbedsGoogleAuth2faCode();
                    boolean useTotp = StringUtils.isNotBlank( googleAuth2faCode );
                    submitOktaMfaCode( driver, wait, totpInput, useTotp, googleAuth2faCode );
                }
            }

            openConfiguredPropertyIfNeeded( driver, wait );

            LOGGER.info( "Loading dashboard..." );
            wait.until( this::isDashboardReady );

            saveCloudbedsSession( driver, jsonRequestFactory.getPropertyId() );
        }
    }
}
