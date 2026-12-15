package com.macbackpackers.scrapers;

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.util.concurrent.RateLimiter;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.macbackpackers.beans.CardDetails;
import com.macbackpackers.beans.JobStatus;
import com.macbackpackers.beans.cloudbeds.requests.ReservationListFilter;
import com.macbackpackers.beans.cloudbeds.responses.ActivityLogEntry;
import com.macbackpackers.beans.cloudbeds.responses.AddNoteResponse;
import com.macbackpackers.beans.cloudbeds.responses.AddPaymentResponse;
import com.macbackpackers.beans.cloudbeds.responses.BookingRoom;
import com.macbackpackers.beans.cloudbeds.responses.CloudbedsJsonResponse;
import com.macbackpackers.beans.cloudbeds.responses.Customer;
import com.macbackpackers.beans.cloudbeds.responses.EmailTemplateInfo;
import com.macbackpackers.beans.cloudbeds.responses.Guest;
import com.macbackpackers.beans.cloudbeds.responses.Reservation;
import com.macbackpackers.beans.cloudbeds.responses.ReservationListResponse;
import com.macbackpackers.beans.cloudbeds.responses.TransactionRecord;
import com.macbackpackers.dao.WordPressDAO;
import com.macbackpackers.exceptions.IORuntimeException;
import com.macbackpackers.jobs.BookingAssignmentEnrichJob;
import com.macbackpackers.exceptions.MissingUserDataException;
import com.macbackpackers.exceptions.PaymentNotAuthorizedException;
import com.macbackpackers.exceptions.PaymentPendingException;
import com.macbackpackers.exceptions.RecordPaymentFailedException;
import com.macbackpackers.exceptions.UnrecoverableFault;
import com.macbackpackers.scrapers.cloudbedsws.AirbnbPrepaidPaymentCriteria;
import com.macbackpackers.scrapers.cloudbedsws.BookingComPrepaidChargeCriteria;
import com.macbackpackers.scrapers.cloudbedsws.EdinburghVisitorLevyBookingCriteria;
import com.macbackpackers.scrapers.cloudbedsws.HostelworldPayNowPaymentCriteria;
import com.macbackpackers.scrapers.cloudbedsws.NonRefundableBookingCriteria;
import com.macbackpackers.scrapers.datainsights.CloudbedsDataInsightsClient;
import com.macbackpackers.scrapers.datainsights.RoomAssignmentsReportRow;
import com.macbackpackers.services.EdinburghVisitorLevyCalculator;
import org.apache.commons.lang3.StringUtils;
import org.htmlunit.Page;
import org.htmlunit.WebClient;
import org.htmlunit.WebRequest;
import org.htmlunit.html.HtmlPage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import java.util.Objects;

@Component
public class CloudbedsScraper {
    
    private final Logger LOGGER = LoggerFactory.getLogger( getClass() );
    
    public static final String TEMPLATE_HWL_CANCELLATION_CHARGE = "Hostelworld Cancellation Charge";
    public static final String TEMPLATE_NON_REFUNDABLE_CHARGE_SUCCESSFUL = "Non-Refundable Charge Successful";
    public static final String TEMPLATE_NON_REFUNDABLE_CHARGE_DECLINED = "Non-Refundable Charge Declined";
    public static final String TEMPLATE_NON_REFUNDABLE_CHARGE_DECLINED_FINAL_WARNING = "Non-Refundable Charge Declined FINAL WARNING";
    public static final String TEMPLATE_STRIPE_PAYMENT_CONFIRMATION = "Stripe Payment Confirmation";
    public static final String TEMPLATE_DEPOSIT_CHARGE_SUCCESSFUL = "Deposit Charge Successful";
    public static final String TEMPLATE_DEPOSIT_CHARGE_DECLINED = "Deposit Charge Declined";
    public static final String TEMPLATE_PAYMENT_LINK = "Payment Link";
    public static final String TEMPLATE_PAYMENT_DECLINED = "Payment Declined";
    public static final String TEMPLATE_COVID19_CLOSING = "Coronavirus- Doors Closing";
    public static final String TEMPLATE_REFUND_PROCESSED = "Refund Processed";
    public static final String TEMPLATE_COVID_PRESTAY = "COVID Pre-Stay Email";
    public static final String TEMPLATE_GROUP_BOOKING_APPROVAL_REQUIRED = "Group Booking Approval Required";
    public static final String TEMPLATE_GROUP_BOOKING_APPROVAL_REQUIRED_PREPAID = "Group Booking Approval Required PREPAID";
    public static final String TEMPLATE_GROUP_BOOKING_PAYMENT_REMINDER = "Group Booking Payment Reminder";
    public static final String TEMPLATE_GUEST_REGISTRATION_REQUEST = "Guest Registration Request";
    /** Folio payment description / idempotency marker for Hostelworld Pay Now third-party payments. */
    public static final String HOSTELWORLD_PAYNOW_PAYMENT_DESCRIPTION = "Hostelworld PayNow channel collect -ronbot";
    /** Folio payment description / idempotency marker for Airbnb prepaid channel-collect payments. */
    public static final String AIRBNB_PREPAID_PAYMENT_DESCRIPTION = "Airbnb channel collect -ronbot";
    /** Suffix on pending CNP notes waiting for guest email confirmation. */
    public static final String NOTE_WILL_POST_AUTOMATICALLY = " will post automatically when customer confirms via email.";
    public static final double DEFAULT_RATE_LIMIT = 1.0; // requests per second

    /** Expire email template cache entries after this many minutes without access. */
    private static final long EMAIL_TEMPLATE_CACHE_TIMEOUT_MINUTES = 5;

    /** Expire booking sub-source id cache entries after this many hours. */
    private static final long BOOKING_SUB_SOURCE_CACHE_HOURS = 24;

    // Per-instance caches: must NOT be static. ronbot-read-api hosts all property
    // contexts in one JVM; a JVM-wide cache would return the wrong hostel's content.
    private volatile JsonObject propertyContent;
    private volatile long propertyContentLoadedAtMs;
    private final Object propertyContentLock = new Object();
    private JsonObject remoteEntries;

    private final LoadingCache<String, EmailTemplateInfo> emailTemplateCache = CacheBuilder.newBuilder()
            .expireAfterAccess( EMAIL_TEMPLATE_CACHE_TIMEOUT_MINUTES, TimeUnit.MINUTES )
            .build( new CacheLoader<String, EmailTemplateInfo>() {
                @Override
                public EmailTemplateInfo load( String templateId ) {
                    throw new UnsupportedOperationException( "Not used." ); // logic defined in get(key, Callable)
                }
            } );

    private static final LoadingCache<String, Set<String>> inclusiveTaxSubSourceIdCache = CacheBuilder.newBuilder()
            .expireAfterWrite( BOOKING_SUB_SOURCE_CACHE_HOURS, TimeUnit.HOURS )
            .build( new CacheLoader<String, Set<String>>() {
                @Override
                public Set<String> load( String propertyId ) {
                    throw new UnsupportedOperationException( "Not used." ); // logic defined in get(key, Callable)
                }
            } );

    private static final LoadingCache<String, Set<String>> nonRefundableSubSourceIdCache = CacheBuilder.newBuilder()
            .expireAfterWrite( BOOKING_SUB_SOURCE_CACHE_HOURS, TimeUnit.HOURS )
            .build( new CacheLoader<String, Set<String>>() {
                @Override
                public Set<String> load( String propertyId ) {
                    throw new UnsupportedOperationException( "Not used." ); // logic defined in get(key, Callable)
                }
            } );

    private static final LoadingCache<String, Set<String>> hostelworldPayNowSubSourceIdCache = CacheBuilder.newBuilder()
            .expireAfterWrite( BOOKING_SUB_SOURCE_CACHE_HOURS, TimeUnit.HOURS )
            .build( new CacheLoader<String, Set<String>>() {
                @Override
                public Set<String> load( String propertyId ) {
                    throw new UnsupportedOperationException( "Not used." ); // logic defined in get(key, Callable)
                }
            } );

    private static final LoadingCache<String, Set<String>> airbnbPrepaidSubSourceIdCache = CacheBuilder.newBuilder()
            .expireAfterWrite( BOOKING_SUB_SOURCE_CACHE_HOURS, TimeUnit.HOURS )
            .build( new CacheLoader<String, Set<String>>() {
                @Override
                public Set<String> load( String propertyId ) {
                    throw new UnsupportedOperationException( "Not used." ); // logic defined in get(key, Callable)
                }
            } );

    private static final LoadingCache<String, Set<String>> bookingComPrepaidSubSourceIdCache = CacheBuilder.newBuilder()
            .expireAfterWrite( BOOKING_SUB_SOURCE_CACHE_HOURS, TimeUnit.HOURS )
            .build( new CacheLoader<String, Set<String>>() {
                @Override
                public Set<String> load( String propertyId ) {
                    throw new UnsupportedOperationException( "Not used." ); // logic defined in get(key, Callable)
                }
            } );

    @Autowired
    private WordPressDAO dao;

    @Autowired
    @Qualifier( "gsonForCloudbeds" )
    private Gson gson;

    @Autowired
    @Qualifier( "gsonForCloudbedsIdentity" )
    private Gson gsonIdentity;

    @Autowired
    private CloudbedsJsonRequestFactory jsonRequestFactory;

    @Autowired
    private CloudbedsDataInsightsClient dataInsightsClient;

    @Value( "${process.jobs.retries:3}" )
    private int MAX_RETRY;

    private RateLimiter rateLimiter;

    /**
     * Retrieves the current Cloudbeds property ID.
     * 
     * @return non-null property ID
     */
    public String getPropertyId() {
        return jsonRequestFactory.getPropertyId();
    }

    /**
     * Returns new instance of a currency format (2 decimals) cause it's not thread safe.
     * 
     * @return new currency format
     */
    public DecimalFormat getCurrencyFormat() {
        return new DecimalFormat( "###0.00" );
    }

    /**
     * Returns the request rate limiter for cloudbeds. This can be overridden with the DB option {@code hbo_cloudbeds_rate_limit},
     * otherwise the default {@link #DEFAULT_RATE_LIMIT} will be used.
     *
     * @return non null rate limiter
     */
    private RateLimiter getRateLimiter() {

        // initialise on first use
        if ( rateLimiter == null ) {
            String rateLimit = dao.getOption( "hbo_cloudbeds_rate_limit" );
            rateLimiter = RateLimiter.create( rateLimit == null ? DEFAULT_RATE_LIMIT : Double.valueOf( rateLimit ) );
        }
        return rateLimiter;
    }

    /**
     * Verifies that we're logged in (or fails fast if not).
     * 
     * @param webClient web client instance to use
     * @throws IOException on connection error
     */
    public synchronized void validateLoggedIn( WebClient webClient ) throws IOException {

        // simple request to see if we're logged in
        // if user not logged in, then response is blank and we throw an exception
        doGetUserPermissionRequest( webClient );
    }

    /**
     * Attempts a simple request to see if current user has access to view CC details functionality.
     * Response should either be access: false, or access: true. Or if they aren't logged in, then
     * an empty response is expected.
     * 
     * @param webClient current web client
     * @return response
     * @throws IOException on network error
     */
    private CloudbedsJsonResponse doGetUserPermissionRequest( WebClient webClient ) throws IOException {
        // we'll just send a sample request; we just want to make sure we get a valid response back
        return doRequestErrorOnFailure( webClient, jsonRequestFactory.createGetUserHasViewCCPermisions(),
                CloudbedsJsonResponse.class, ( resp, json ) -> LOGGER.info( json ) );
    }

    /**
     * Goes to the Cloudbeds dashboard.
     * 
     * @param webClient web client instance to use
     * @return dashboard page
     * @throws IOException on navigation failure
     */
    public HtmlPage loadDashboard( WebClient webClient ) throws IOException {
        HtmlPage loadedPage = webClient.getPage( "https://hotels.cloudbeds.com/connect/" + getPropertyId() );
        if ( loadedPage.getUrl().getPath().contains( "/login" ) ) {
            LOGGER.info( "Oops, I don't think we're logged in." );
            throw new UnrecoverableFault( "Not logged in. Update session data." );
        }
        return loadedPage;
    }

    /**
     * Goes to the reservation page.
     * 
     * @param webClient web client instance to use
     * @param reservationId cloudbeds reservation id (in URL)
     * @return reservation page
     * @throws IOException on navigation failure
     */
    public HtmlPage loadReservationPage( WebClient webClient, String reservationId ) throws IOException {
        HtmlPage loadedPage = webClient.getPage( "https://hotels.cloudbeds.com/connect/" + getPropertyId() + "#/reservations/" + reservationId );
        if ( loadedPage.getUrl().getPath().contains( "/login" ) ) {
            LOGGER.info( "Oops, I don't think we're logged in." );
            throw new UnrecoverableFault( "Not logged in. Update session data." );
        }
        return loadedPage;
    }

    /**
     * Loads the given reservation by ID.
     * 
     * @param webClient web client instance to use
     * @param reservationId unique cloudbeds reservation ID
     * @return the loaded reservation (not-null)
     * @throws IOException on load failure
     * @throws MissingUserDataException if reservation not found
     */
    public Reservation getReservation( WebClient webClient, String reservationId ) throws IOException {
        return getReservation( webClient, reservationId, false );
    }

    /**
     * Loads the given reservation by identifier (the number shown under the guest name,
     * as referenced in the activity log).
     * 
     * @param webClient web client instance to use
     * @param identifier reservation identifier
     * @return the loaded reservation (not-null)
     * @throws IOException on load failure
     * @throws MissingUserDataException if reservation not found
     */
    public Reservation getReservationByIdentifier( WebClient webClient, String identifier ) throws IOException {
        return getReservation( webClient, identifier, true );
    }

    private Reservation getReservation( WebClient webClient, String id, boolean isIdentifier ) throws IOException {

        Reservation r = doRequestErrorOnFailure( webClient, jsonRequestFactory.createGetReservationRequest(
                id, isIdentifier, getBillingPortalId( webClient ), getFrontVersion( webClient ) ), Reservation.class,
                ( resv, jsonResponse ) -> {
                    // need to parse the credit_cards object manually to check for presence
                    JsonObject rootElem = fromJson( jsonResponse, JsonObject.class );
                    JsonElement creditCardsElem = rootElem.get( "credit_cards" );
                    if ( creditCardsElem.isJsonObject() && creditCardsElem.getAsJsonObject().entrySet().size() > 0 ) {
                        String cardId = null;
                        for ( Iterator<Entry<String, JsonElement>> it = creditCardsElem.getAsJsonObject().entrySet().iterator() ; it.hasNext() ; ) {
                            cardId = it.next().getKey();

                            // save the last one on the list (if more than one)
                            JsonObject cardObj = creditCardsElem.getAsJsonObject().get( cardId ).getAsJsonObject();
                            if ( false == cardObj.get( "is_cc_data_purged" ).getAsBoolean() &&
                                    cardObj.get( "is_active" ).getAsBoolean() ) {
                                resv.setCreditCardId( cardId );
                                resv.setCreditCardType( cardObj.get( "card_type" ).getAsString() );
                                resv.setCreditCardLast4Digits( cardObj.get( "card_number" ).getAsString() );
                            }
                        }
                    }
                } );
        return r;
    }
    
    /**
     * Gets reservation but retries {@code MAX_RETRY} number of times before failing.
     * 
     * @param webClient web client instance to use
     * @param reservationId the reservation to query
     * @return non-null reservation
     */
    public Reservation getReservationRetry( WebClient webClient, String reservationId ) {
        for ( int i = 0 ; i < MAX_RETRY ; i++ ) {
            try {
                Reservation r = getReservation( webClient, reservationId );
                LOGGER.info( Objects.toString( r.getThirdPartyIdentifier(), r.getIdentifier() ) + ": " + r.getFirstName() + " " + r.getLastName() );
                LOGGER.info( "Source: " + r.getSourceName() );
                LOGGER.info( "Status: " + r.getStatus() );
                LOGGER.info( "Checkin: " + r.getCheckinDate() );
                LOGGER.info( "Checkout: " + r.getCheckoutDate() );
                LOGGER.info( "Grand Total: " + r.getGrandTotal() );
                LOGGER.info( "Balance Due: " + r.getBalanceDue() );
                return r;
            }
            catch ( IOException ex ) {
                LOGGER.error( "Failed to retrieve reservation " + reservationId, ex );
            }
        }
        throw new IORuntimeException( "Max attempts made to retrieve reservation " + reservationId );
    }

    /**
     * Get all reservations staying between the given stay date range.
     * 
     * @param webClient web client instance to use
     * @param stayDateStart stay date (inclusive)
     * @param stayDateEnd stay date (inclusive)
     * @return non-null list of customer reservations
     * @throws IOException
     */
    public List<Customer> getReservations( WebClient webClient, LocalDate stayDateStart, LocalDate stayDateEnd ) throws IOException {
        return getReservationList( webClient, new ReservationListFilter().stayDate( stayDateStart, stayDateEnd ) );
    }

    /**
     * Get all reservations within the given date ranges.
     * 
     * @param webClient web client instance to use
     * @param stayDateStart stay date (inclusive)
     * @param stayDateEnd stay date (inclusive)
     * @param checkinDateStart checkin date (inclusive)
     * @param checkinDateEnd checkin date (inclusive)
     * @param statuses comma-delimited list of statuses (optional)
     * @return non-null list of customer reservations
     * @throws IOException
     */
    public List<Customer> getReservations( WebClient webClient, LocalDate stayDateStart, LocalDate stayDateEnd,
                                           LocalDate checkinDateStart, LocalDate checkinDateEnd, String statuses ) throws IOException {
        return getReservations( webClient, stayDateStart, stayDateEnd,
                checkinDateStart, checkinDateEnd, null, null, null, null, statuses );
    }

    /**
     * Get all reservations within the given date ranges.
     *
     * @param webClient web client instance to use
     * @param stayDateStart stay date (inclusive; optional)
     * @param stayDateEnd stay date (inclusive; optional)
     * @param checkinDateStart checkin date (inclusive; optional)
     * @param checkinDateEnd checkin date (inclusive; optional)
     * @param checkoutDateStart checkout date (inclusive; optional)
     * @param checkoutDateEnd checkout date (inclusive; optional)
     * @param bookingDateStart (inclusive; optional)
     * @param bookingDateEnd (inclusive; optional)
     * @param statuses comma-delimited list of statuses (optional)
     * @return non-null list of customer reservations
     * @throws IOException
     */
    public List<Customer> getReservations( WebClient webClient, LocalDate stayDateStart, LocalDate stayDateEnd,
                                           LocalDate checkinDateStart, LocalDate checkinDateEnd, LocalDate checkoutDateStart, LocalDate checkoutDateEnd,
                                           LocalDate bookingDateStart, LocalDate bookingDateEnd, String statuses ) throws IOException {
        return getReservations( webClient, stayDateStart, stayDateEnd, checkinDateStart, checkinDateEnd,
                checkoutDateStart, checkoutDateEnd, bookingDateStart, bookingDateEnd, statuses, null );
    }

    /**
     * Same as {@link #getReservations(WebClient, LocalDate, LocalDate, LocalDate, LocalDate, LocalDate, LocalDate, LocalDate, LocalDate, String)}
     * with optional Cloudbeds booking source names (OTA display names). When {@code bookingSourceNames} is null or empty,
     * source filtering is not applied.
     */
    public List<Customer> getReservations( WebClient webClient, LocalDate stayDateStart, LocalDate stayDateEnd,
            LocalDate checkinDateStart, LocalDate checkinDateEnd, LocalDate checkoutDateStart, LocalDate checkoutDateEnd,
            LocalDate bookingDateStart, LocalDate bookingDateEnd, String statuses, String[] bookingSourceNames ) throws IOException {
        ReservationListFilter filter = new ReservationListFilter()
                .stayDate( stayDateStart, stayDateEnd )
                .checkinDate( checkinDateStart, checkinDateEnd )
                .checkoutDate( checkoutDateStart, checkoutDateEnd )
                .bookedDate( bookingDateStart, bookingDateEnd )
                .statuses( statuses );
        if ( bookingSourceNames != null && bookingSourceNames.length > 0 ) {
            filter.sourceIds( lookupBookingSourceIds( webClient, bookingSourceNames ) );
        }
        return getReservationList( webClient, filter );
    }

    /**
     * Get all reservations staying between the given checkin date range.
     * 
     * @param webClient web client instance to use
     * @param checkinDateStart checkin date (inclusive)
     * @param checkinDateEnd checkin date (inclusive)
     * @return non-null list of customer reservations
     * @throws IOException
     */
    public List<Customer> getReservationsByCheckinDate( WebClient webClient, LocalDate checkinDateStart, LocalDate checkinDateEnd ) throws IOException {
        return getReservationList( webClient, new ReservationListFilter().checkinDate( checkinDateStart, checkinDateEnd ) );
    }

    /**
     * Get all reservations booked between the given checkin date range.
     * 
     * @param webClient web client instance to use
     * @param bookingDateStart checkin date (inclusive)
     * @param bookingDateEnd checkin date (inclusive)
     * @param statuses comma-delimited list of statuses (optional)
     * @return non-null list of reservations
     * @throws IOException
     */
    public List<Customer> getReservationsByBookingDate( WebClient webClient,
            LocalDate bookingDateStart, LocalDate bookingDateEnd, String statuses ) throws IOException {
        return getReservationList( webClient, new ReservationListFilter()
                .bookedDate( bookingDateStart, bookingDateEnd )
                .statuses( statuses ) );
    }

    /**
     * Get all reservations matching the given query.
     * 
     * @param webClient web client instance to use
     * @param query the query string
     * @return non-null list of customer reservations
     * @throws IOException
     */
    public List<Customer> getReservations( WebClient webClient, String query ) throws IOException {
        return getReservationList( webClient, new ReservationListFilter().searchInput( query ) );
    }

    /**
     * Get all reservations matching the given filter from {@code mapi/reservation/list},
     * fetching every page until the full resultset has been retrieved.
     * 
     * @param webClient web client instance to use
     * @param filter filter criteria
     * @return non-null list of customer reservations
     * @throws IOException
     */
    private List<Customer> getReservationList( WebClient webClient, ReservationListFilter filter ) throws IOException {
        return getReservationList( webClient, filter, Integer.MAX_VALUE );
    }

    /**
     * Same as {@link #getReservationList(WebClient, ReservationListFilter)} but stops paging once
     * {@code maxResults} rows have been retrieved.
     * 
     * @param webClient web client instance to use
     * @param filter filter criteria
     * @param maxResults maximum number of rows to return
     * @return non-null list of at most {@code maxResults} customer reservations
     * @throws IOException
     */
    public List<Customer> getReservationList( WebClient webClient, ReservationListFilter filter, int maxResults ) throws IOException {
        // keyed by id: rows can shift across pages if bookings are created while paging
        Map<String, Customer> results = new LinkedHashMap<>();
        for ( int page = 1 ; results.size() < maxResults ; page++ ) {
            JsonObject jobject = doRequest( webClient, jsonRequestFactory.createReservationListRequest( filter, page ) );
            ReservationListResponse response = gsonIdentity.fromJson( jobject, ReservationListResponse.class );
            if ( response == null || response.getData() == null ) {
                throw new MissingUserDataException( "Failed to retrieve reservations." );
            }
            response.getData().forEach( r -> results.putIfAbsent( r.getId(), r.toCustomer() ) );
            LOGGER.debug( "Retrieved reservation list page {}: {} rows ({} of {} total)",
                    page, response.getData().size(), results.size(), response.getTotal() );
            if ( response.getData().size() < CloudbedsJsonRequestFactory.RESERVATION_LIST_PAGE_SIZE
                    || results.size() >= response.getTotal() ) {
                break;
            }
        }
        return results.values().stream().limit( maxResults ).collect( Collectors.toList() );
    }

    /**
     * Get all customers/reservations, paging through the results.
     * 
     * @param webClient web client instance to use
     * @param requestForStart creates the request for the page starting at the given row offset
     * @return non-null list of customer reservations (unique by id)
     * @throws IOException
     */
    private List<Customer> getCustomers( WebClient webClient, DataTablesRequestFactory requestForStart ) throws IOException {
        Map<String, Customer> results = new LinkedHashMap<>();
        for ( JsonElement row : DataTablesPaging.fetchAllRows( start -> doRequest( webClient, requestForStart.create( start ) ) ) ) {
            Customer c = gson.fromJson( row, Customer.class );
            results.putIfAbsent( c.getId(), c );
        }
        return new ArrayList<>( results.values() );
    }

    /** Creates a DataTables request for the page starting at the given row offset. */
    @FunctionalInterface
    private interface DataTablesRequestFactory {
        WebRequest create( int displayStart ) throws IOException;
    }

    /**
     * Checks if there are any transactions with the given vendorTxCode for the given reservation.
     * 
     * @param webClient web client instance to use
     * @param res cloudbeds reservation
     * @param vendorTxCode unique merchant identifier
     * @return non-null list of transactions
     * @throws IOException
     */
    public boolean isExistsPaymentWithVendorTxCode( WebClient webClient, Reservation res, String vendorTxCode ) throws IOException {
        
        WebRequest requestSettings = jsonRequestFactory.createGetTransactionsByReservationRequest( res, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        JsonObject rpt = doRequest( webClient, requestSettings );

        // look for the existence of a payment record with matching vendor tx code
        Pattern p = Pattern.compile( "VendorTxCode: (.*?)," );
        Optional<String> txnNote = StreamSupport.stream(
                rpt.get( "records" ).getAsJsonArray().spliterator(), false )
                .filter( r -> r.getAsJsonObject().has( "notes" ) )
                .map( r -> r.getAsJsonObject().get( "notes" ).getAsString() )
                .filter( n -> {
                    Matcher m = p.matcher( n );
                    return m.find() && vendorTxCode.equals( m.group( 1 ) );
                } )
                .findFirst();
        return txnNote.isPresent();
    }

    /**
     * Returns true if any folio transaction description or notes contains the given substring.
     */
    public boolean isExistsPaymentWithDescription( WebClient webClient, Reservation res, String descriptionSubstring )
            throws IOException {
        if ( StringUtils.isBlank( descriptionSubstring ) ) {
            return false;
        }
        return getTransactionsByReservation( webClient, res.getReservationId() ).stream()
                .anyMatch( t -> StringUtils.contains( t.getDescription(), descriptionSubstring )
                        || StringUtils.contains( t.getNotes(), descriptionSubstring )
                        || StringUtils.contains( t.getOriginalDescription(), descriptionSubstring ) );
    }

    /**
     * Returns the (Stripe) transaction charge identifier for the given reservation.
     * 
     * @param webClient
     * @param res cloudbeds reservation
     * @param id unique transaction id
     * @return (Stripe) charge identifier
     * @throws IOException
     */
    public TransactionRecord getStripeTransaction( WebClient webClient, Reservation res, String id ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createGetTransactionsByReservationRequest(
                res, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        JsonObject rpt = doRequest( webClient, requestSettings );

        // look for a charge id for the matching transaction
        Optional<TransactionRecord> txnRecord = StreamSupport.stream(
                rpt.get( "records" ).getAsJsonArray().spliterator(), false )
                .filter( r -> id.equals( r.getAsJsonObject().get( "id" ).getAsString() ) )
                .map( r -> gson.fromJson( r, TransactionRecord.class ) )
                .findFirst();

        if ( false == txnRecord.isPresent() ) {
            throw new MissingUserDataException( "Unable to find transaction " + id );
        }
        return txnRecord.get();
    }

    /**
     * Returns the transactions which are available to refund for the given reservation.
     *
     * @param webClient
     * @param reservationId cloudbeds reservation
     * @return List of transactions
     * @throws IOException
     */
    public List<TransactionRecord> getTransactionsForRefund( WebClient webClient, String reservationId ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createGetTransactionsForRefundModalRequest(
                reservationId, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        JsonObject rpt = doRequest( webClient, requestSettings );
        return StreamSupport.stream( rpt.get( "records" ).getAsJsonArray().spliterator(), false )
                .map( r -> gson.fromJson( r, TransactionRecord.class ) )
                .collect( Collectors.toList() );
    }

    /**
     * Checks if there are any refund transactions for the given reservation.
     * 
     * @param webClient web client instance to use
     * @param res cloudbeds reservation
     * @return refunds found
     * @throws IOException
     */
    public boolean isExistsRefund( WebClient webClient, Reservation res ) throws IOException {
        
        WebRequest requestSettings = jsonRequestFactory.createGetTransactionsByReservationRequest(
                res, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        JsonObject rpt = doRequest( webClient, requestSettings );

        // look for the existence of a refund payment record
        Optional<JsonElement> refundTxn = StreamSupport.stream(
                rpt.get( "records" ).getAsJsonArray().spliterator(), false )
                .filter( r -> "1".equals( r.getAsJsonObject().get( "is_refund" ).getAsString() ) )
                .findFirst();
        return refundTxn.isPresent();
    }

    /**
     * Resolves a property tax ID for the Edinburgh Visitor Levy by matching English labels that
     * contain "edinburgh visitor levy" (and "inclusive" when {@code inclusive} is true). Prefers
     * active taxes whose name does not contain "Before" (archived renames).
     */
    public String resolveVisitorLevyTaxId( WebClient webClient, boolean inclusive ) throws IOException {
        JsonObject propertyContent = getPropertyContent( webClient );
        return findVisitorLevyTaxId( propertyContent, inclusive )
                .orElseThrow( () -> new MissingUserDataException(
                        "Unable to resolve " + ( inclusive ? "inclusive" : "exclusive" )
                                + " Edinburgh Visitor Levy tax ID from property content" ) );
    }

    /**
     * Resolves a property tax ID whose English name equals {@code exactName} exactly.
     */
    public String resolveTaxIdByExactEnglishName( WebClient webClient, String exactName ) throws IOException {
        JsonObject propertyContent = getPropertyContent( webClient );
        return findTaxIdByExactEnglishName( propertyContent, exactName )
                .orElseThrow( () -> new MissingUserDataException(
                        "Unable to resolve tax ID for exact name \"" + exactName + "\" from property content" ) );
    }

    /**
     * Finds an EVL tax ID in property-content JSON. Prefer names without {@code Before}.
     */
    public static Optional<String> findVisitorLevyTaxId( JsonObject propertyContent, boolean inclusive ) {
        if ( propertyContent == null || false == propertyContent.has( "taxes" ) ) {
            return Optional.empty();
        }
        List<JsonObject> matches = StreamSupport.stream(
                propertyContent.get( "taxes" ).getAsJsonArray().spliterator(), false )
                .map( JsonElement::getAsJsonObject )
                .filter( tax -> tax.has( "name_langs" )
                        && tax.get( "name_langs" ).getAsJsonObject().has( "en" ) )
                .filter( tax -> {
                    String name = tax.get( "name_langs" ).getAsJsonObject().get( "en" ).getAsString();
                    return inclusive
                            ? EdinburghVisitorLevyCalculator.isInclusiveVisitorLevyLabel( name )
                            : EdinburghVisitorLevyCalculator.isExclusiveVisitorLevyLabel( name );
                } )
                .collect( Collectors.toList() );
        if ( matches.isEmpty() ) {
            return Optional.empty();
        }
        JsonObject preferred = matches.stream()
                .filter( tax -> false == tax.get( "name_langs" ).getAsJsonObject().get( "en" )
                        .getAsString().toLowerCase( Locale.ROOT ).contains( "before" ) )
                .findFirst()
                .orElse( matches.get( 0 ) );
        return Optional.of( preferred.get( "id" ).getAsString() );
    }

    /**
     * Finds a tax ID whose English {@code name_langs.en} equals {@code exactName} exactly.
     */
    public static Optional<String> findTaxIdByExactEnglishName( JsonObject propertyContent, String exactName ) {
        if ( propertyContent == null || false == propertyContent.has( "taxes" ) || exactName == null ) {
            return Optional.empty();
        }
        return StreamSupport.stream( propertyContent.get( "taxes" ).getAsJsonArray().spliterator(), false )
                .map( JsonElement::getAsJsonObject )
                .filter( tax -> tax.has( "name_langs" )
                        && tax.get( "name_langs" ).getAsJsonObject().has( "en" )
                        && tax.has( "id" ) )
                .filter( tax -> exactName.equals(
                        tax.get( "name_langs" ).getAsJsonObject().get( "en" ).getAsString() ) )
                .map( tax -> tax.get( "id" ).getAsString() )
                .findFirst();
    }

    /**
     * Adds a visitor levy charge to the first booking room on the reservation.
     */
    public void addVisitorLevyCharge( WebClient webClient, Reservation res, String taxId, BigDecimal amount ) throws IOException {
        BookingRoom bookingRoom = res.getBookingRooms().get( 0 );
        WebRequest requestSettings = jsonRequestFactory.createAddNewFeeOrTaxRequest(
                res.getReservationId(), bookingRoom.getId(), taxId, amount,
                getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        doRequest( webClient, requestSettings );
        LOGGER.info( "Added visitor levy charge of {} to reservation {}", amount, res.getReservationId() );
    }

    /**
     * Adjusts the visitor levy on the first booking room on the reservation.
     */
    public void adjustVisitorLevyCharge( WebClient webClient, Reservation res, String taxId,
            BigDecimal amount, String notes ) throws IOException {
        BookingRoom bookingRoom = res.getBookingRooms().get( 0 );
        WebRequest requestSettings = jsonRequestFactory.createAddNewAdjustRequest(
                res, bookingRoom.getId(), taxId, amount, notes,
                getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        doRequest( webClient, requestSettings );
        LOGGER.info( "Adjusted visitor levy by {} on reservation {}", amount, res.getReservationId() );
    }

    /**
     * Returns all posted folio transactions for a reservation.
     */
    public List<TransactionRecord> getTransactionsByReservation( WebClient webClient, String reservationId )
            throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createGetTransactionsByReservationRequest(
                reservationId, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        JsonObject rpt = doRequest( webClient, requestSettings );
        return StreamSupport.stream( rpt.get( "records" ).getAsJsonArray().spliterator(), false )
                .map( r -> gson.fromJson( r, TransactionRecord.class ) )
                .collect( Collectors.toList() );
    }

    private static final DateTimeFormatter FOLIO_TRANSACTION_DATETIME =
            DateTimeFormatter.ofPattern( "dd/MM/yyyy HH:mm:ss" );

    /**
     * Voids a manual tax/fee folio line.
     */
    public void voidFeeOrTaxTransaction( WebClient webClient, String reservationId, String transactionId )
            throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createVoidFeeOrTaxTransactionRequest(
                reservationId, transactionId, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        doRequest( webClient, requestSettings );
        LOGGER.info( "Voided EVL tax transaction {} on reservation {}.", transactionId, reservationId );
    }

    /**
     * Voids a folio adjustment line.
     */
    public void voidAdjustment( WebClient webClient, String reservationId, String adjustmentId ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createVoidAdjustmentRequest(
                reservationId, adjustmentId, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        doRequest( webClient, requestSettings );
        LOGGER.info( "Voided EVL adjustment {} on reservation {}.", adjustmentId, reservationId );
    }

    /**
     * Voids a single voidable visitor-levy folio line when its contribution exactly offsets {@code delta}.
     *
     * @return {@code true} if a matching line was voided
     */
    public boolean tryVoidMatchingVisitorLevyTransaction( WebClient webClient, Reservation res,
            BigDecimal delta ) throws IOException {
        List<TransactionRecord> transactions = getTransactionsByReservation( webClient, res.getReservationId() );
        Optional<TransactionRecord> match = findVoidableVisitorLevyTransactionForDelta( transactions, delta );
        if ( false == match.isPresent() ) {
            return false;
        }
        voidVisitorLevyTransaction( webClient, res.getReservationId(), match.get() );
        return true;
    }

    /**
     * Voids all voidable visitor-levy tax and adjustment folio lines (adjustments first, then tax
     * charges). Used when a canceled/no-show booking still has bot-added EVL lines on the folio.
     *
     * @return number of folio lines voided
     */
    public int voidVoidableVisitorLevyTransactions( WebClient webClient, Reservation res ) throws IOException {
        List<TransactionRecord> voidable = listVoidableVisitorLevyTransactions(
                getTransactionsByReservation( webClient, res.getReservationId() ) );
        String reservationId = res.getReservationId();
        int voided = 0;
        for ( TransactionRecord txn : voidable ) {
            voidVisitorLevyTransaction( webClient, reservationId, txn );
            voided++;
        }
        return voided;
    }

    public void voidVisitorLevyTransaction( WebClient webClient, String reservationId, TransactionRecord txn )
            throws IOException {
        if ( "adjustment".equalsIgnoreCase( txn.getType() ) ) {
            voidAdjustment( webClient, reservationId, txn.getId() );
        }
        else if ( "tax".equalsIgnoreCase( txn.getType() ) ) {
            voidFeeOrTaxTransaction( webClient, reservationId, txn.getId() );
        }
    }

    /**
     * Returns voidable visitor-levy folio lines (adjustments before tax charges).
     */
    static List<TransactionRecord> listVoidableVisitorLevyTransactions( List<TransactionRecord> records ) {
        List<TransactionRecord> adjustments = new ArrayList<>();
        List<TransactionRecord> taxes = new ArrayList<>();
        for ( TransactionRecord record : records ) {
            if ( false == isVoidableVisitorLevyTransaction( record ) ) {
                continue;
            }
            if ( "adjustment".equalsIgnoreCase( record.getType() ) ) {
                adjustments.add( record );
            }
            else if ( "tax".equalsIgnoreCase( record.getType() ) ) {
                taxes.add( record );
            }
        }
        List<TransactionRecord> result = new ArrayList<>( adjustments.size() + taxes.size() );
        result.addAll( adjustments );
        result.addAll( taxes );
        return result;
    }

    /**
     * Returns voidable tax/adjustment folio lines whose description equals {@code exactDescription}
     * (adjustments before tax charges).
     */
    public static List<TransactionRecord> listVoidableTransactionsWithDescription( List<TransactionRecord> records,
            String exactDescription ) {
        List<TransactionRecord> adjustments = new ArrayList<>();
        List<TransactionRecord> taxes = new ArrayList<>();
        for ( TransactionRecord record : records ) {
            if ( false == isVoidableTransactionWithDescription( record, exactDescription ) ) {
                continue;
            }
            if ( "adjustment".equalsIgnoreCase( record.getType() ) ) {
                adjustments.add( record );
            }
            else if ( "tax".equalsIgnoreCase( record.getType() ) ) {
                taxes.add( record );
            }
        }
        List<TransactionRecord> result = new ArrayList<>( adjustments.size() + taxes.size() );
        result.addAll( adjustments );
        result.addAll( taxes );
        return result;
    }

    private static boolean isVoidableTransactionWithDescription( TransactionRecord record,
            String exactDescription ) {
        if ( record == null || record.isVoided() || false == record.isVoidable() ) {
            return false;
        }
        if ( exactDescription == null || false == exactDescription.equals( record.getDescription() ) ) {
            return false;
        }
        String type = record.getType();
        return "adjustment".equalsIgnoreCase( type ) || "tax".equalsIgnoreCase( type );
    }

    /**
     * Finds a voidable visitor-levy folio line whose contribution exactly offsets {@code delta}.
     * Voiding a line with contribution {@code C} changes total EVL by {@code -C}, so we match
     * {@code C = -delta}. When multiple lines match, returns the most recent.
     */
    static Optional<TransactionRecord> findVoidableVisitorLevyTransactionForDelta(
            List<TransactionRecord> records, BigDecimal delta ) {
        BigDecimal targetContribution = delta.negate().setScale( 2, RoundingMode.HALF_UP );
        return records.stream()
                .filter( CloudbedsScraper::isVoidableVisitorLevyTransaction )
                .filter( record -> record.getVisitorLevyContribution().compareTo( targetContribution ) == 0 )
                .max( Comparator.comparing( CloudbedsScraper::parseTransactionDatetime ) );
    }

    private static LocalDateTime parseTransactionDatetime( TransactionRecord record ) {
        String datetime = record.getDatetimeTransaction();
        if ( datetime == null || StringUtils.isBlank( datetime ) ) {
            return LocalDateTime.MIN;
        }
        try {
            return LocalDateTime.parse( datetime, FOLIO_TRANSACTION_DATETIME );
        }
        catch ( DateTimeParseException e ) {
            return LocalDateTime.MIN;
        }
    }

    private static boolean isVoidableVisitorLevyTransaction( TransactionRecord record ) {
        if ( record == null || record.isVoided() || false == record.isVoidable() ) {
            return false;
        }
        if ( false == EdinburghVisitorLevyCalculator.isVisitorLevyLabel( record.getDescription() ) ) {
            return false;
        }
        String type = record.getType();
        return "adjustment".equalsIgnoreCase( type ) || "tax".equalsIgnoreCase( type );
    }

    /**
     * Runs the Room Assignments report for the given stay date and the day after.
     * 
     * @param webClient web client instance to use
     * @param stayDate the date we're searching on
     * @return non-null list of bed assignments
     * @throws IOException on failure
     */
    public List<RoomAssignmentsReportRow> getRoomAssignmentsReport( WebClient webClient, LocalDate stayDate ) throws IOException {
        return getRoomAssignmentsReport( webClient, stayDate, stayDate.plusDays( 1 ) );
    }

    /**
     * Runs the Room Assignments report (Data Insights) for all room types.
     * 
     * @param webClient web client instance to use
     * @param stayDateFrom first stay date (inclusive)
     * @param stayDateTo last stay date (inclusive)
     * @return non-null list of bed assignments, one per bed per room type per stay date
     * @throws IOException on failure
     */
    public List<RoomAssignmentsReportRow> getRoomAssignmentsReport( WebClient webClient, LocalDate stayDateFrom,
            LocalDate stayDateTo ) throws IOException {
        LOGGER.info( "Fetching room assignments for " + stayDateFrom.format( DateTimeFormatter.ISO_LOCAL_DATE )
                + " to " + stayDateTo.format( DateTimeFormatter.ISO_LOCAL_DATE ) );
        return dataInsightsClient.queryRoomAssignments( webClient, stayDateFrom, stayDateTo );
    }

    /**
     * Room types listing (same shape as Cloudbeds Property Settings → Accommodation Types index).
     *
     * @param webClient client
     * @return parsed JSON ({@code success}, {@code data} array)
     * @throws IOException on transport / API failure
     */
    public JsonObject fetchRoomTypesFind( WebClient webClient ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createRoomTypesFindRequest();
        return doRequest( webClient, requestSettings );
    }

    /**
     * Single room type with {@code accommodation_names} (bed-level labels).
     *
     * @param webClient client
     * @param roomTypeId room type id from {@link #fetchRoomTypesFind}
     * @return parsed JSON ({@code success}, {@code data} object)
     * @throws IOException on transport / API failure
     */
    public JsonObject fetchRoomTypesFindOne( WebClient webClient, String roomTypeId ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createRoomTypesFindOneRequest( roomTypeId, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        return doRequest( webClient, requestSettings );
    }

    /**
     * Live sellable bed counts per room type and night from {@code /connect/availability/get}.
     * Closed or missing nights are treated as 0 sellable beds.
     *
     * @param webClient client
     * @param dateStart inclusive start (first night)
     * @param dateEnd inclusive end (last night)
     * @param roomTypeIds Cloudbeds room type ids
     * @return map of roomTypeId → (date → sell count)
     * @throws IOException on transport / API failure
     */
    public Map<String, Map<LocalDate, Integer>> fetchAvailability( WebClient webClient,
            LocalDate dateStart, LocalDate dateEnd, Collection<String> roomTypeIds ) throws IOException {
        if ( roomTypeIds == null || roomTypeIds.isEmpty() ) {
            return Collections.emptyMap();
        }
        WebRequest requestSettings = jsonRequestFactory.createGetAvailability(
                dateStart, dateEnd, roomTypeIds, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        JsonObject response = doRequest( webClient, requestSettings );
        Map<String, Map<LocalDate, Integer>> result = new HashMap<>();
        if ( response.get( "data" ) == null || !response.get( "data" ).isJsonObject() ) {
            return result;
        }
        JsonObject data = response.getAsJsonObject( "data" );
        for ( Entry<String, JsonElement> rateEntry : data.entrySet() ) {
            // keys are "0-<roomTypeId>"
            String rateKey = rateEntry.getKey();
            String roomTypeId = rateKey.contains( "-" ) ? rateKey.substring( rateKey.indexOf( '-' ) + 1 ) : rateKey;
            if ( !rateEntry.getValue().isJsonObject() ) {
                continue;
            }
            JsonObject rateObj = rateEntry.getValue().getAsJsonObject();
            if ( rateObj.get( "available" ) == null || !rateObj.get( "available" ).isJsonObject() ) {
                continue;
            }
            Map<LocalDate, Integer> byDate = new HashMap<>();
            for ( Entry<String, JsonElement> dayEntry : rateObj.getAsJsonObject( "available" ).entrySet() ) {
                if ( !dayEntry.getValue().isJsonObject() ) {
                    byDate.put( LocalDate.parse( dayEntry.getKey() ), 0 );
                    continue;
                }
                JsonObject day = dayEntry.getValue().getAsJsonObject();
                boolean closed = day.has( "closed" ) && !day.get( "closed" ).isJsonNull() && day.get( "closed" ).getAsBoolean();
                int sell = 0;
                if ( !closed && day.has( "sell" ) && !day.get( "sell" ).isJsonNull() ) {
                    try {
                        sell = Integer.parseInt( day.get( "sell" ).getAsString() );
                    }
                    catch ( NumberFormatException ex ) {
                        sell = 0;
                    }
                }
                byDate.put( LocalDate.parse( dayEntry.getKey() ), sell );
            }
            result.put( roomTypeId, byDate );
        }
        return result;
    }

    /**
     * Add a payment record to the given reservation.
     * 
     * @param webClient web client instance to use
     * @param res cloudbeds reservation
     * @param amount amount to add
     * @param description description of payment
     * @throws IOException on page load failure
     */
    public void addPayment( WebClient webClient, Reservation res, BigDecimal amount, String description ) throws IOException {

        // first we need to find a "room" we're booking to
        // it doesn't actually map to a room, just an assigned guest
        // it doesn't even have to be an allocated room
        if ( res.getBookingRooms() == null || res.getBookingRooms().isEmpty() ) {
            throw new MissingUserDataException( "Unable to find allocation to assign payment to!" );
        }

        // just take the first one
        BookingRoom bookingRoom = res.getBookingRooms().get( 0 );
        WebRequest requestSettings = jsonRequestFactory.createAddNewPaymentRequest(
                bookingRoom.getId(), amount, description );
        doRequestErrorOnFailure( webClient, requestSettings, CloudbedsJsonResponse.class, null );
    }

    /**
     * Records a third-party (Terceiros) payment on the reservation folio without charging a card.
     *
     * @param webClient web client instance to use
     * @param res cloudbeds reservation
     * @param amount amount to record
     * @param description payment description
     * @throws IOException on request failure
     */
    public void addThirdPartyPayment( WebClient webClient, Reservation res, BigDecimal amount, String description )
            throws IOException {
        if ( res.getBookingRooms() == null || res.getBookingRooms().isEmpty() ) {
            throw new MissingUserDataException( "Unable to find allocation to assign payment to!" );
        }
        BookingRoom bookingRoom = res.getBookingRooms().get( 0 );
        LOGGER.info( "Recording third-party payment of {} on reservation {} ({})",
                getCurrencyFormat().format( amount ), res.getReservationId(), description );
        WebRequest requestSettings = jsonRequestFactory.createAddThirdPartyPaymentRequest(
                bookingRoom.getId(), amount, description );
        doRequestErrorOnFailure( webClient, requestSettings, CloudbedsJsonResponse.class, null );
    }

    /**
     * Records an AirBnB Prepaid Card payment on the reservation folio without charging a guest card.
     */
    public void addAirbnbPrepaidPayment( WebClient webClient, Reservation res, BigDecimal amount, String description )
            throws IOException {
        if ( res.getBookingRooms() == null || res.getBookingRooms().isEmpty() ) {
            throw new MissingUserDataException( "Unable to find allocation to assign payment to!" );
        }
        BookingRoom bookingRoom = res.getBookingRooms().get( 0 );
        LOGGER.info( "Recording Airbnb prepaid payment of {} on reservation {} ({})",
                getCurrencyFormat().format( amount ), res.getReservationId(), description );
        WebRequest requestSettings = jsonRequestFactory.createAddAirbnbPrepaidPaymentRequest(
                bookingRoom.getId(), amount, description );
        doRequestErrorOnFailure( webClient, requestSettings, CloudbedsJsonResponse.class, null );
    }

    /**
     * Records an AirBnB Prepaid Card refund (note-style) without charging a guest card.
     */
    public void addAirbnbPrepaidRefund( WebClient webClient, Reservation res, BigDecimal amount, String description )
            throws IOException {
        if ( res.getBookingRooms() == null || res.getBookingRooms().isEmpty() ) {
            throw new MissingUserDataException( "Unable to find allocation to assign refund to!" );
        }
        BookingRoom bookingRoom = res.getBookingRooms().get( 0 );
        LOGGER.info( "Recording Airbnb prepaid refund of {} on reservation {} ({})",
                getCurrencyFormat().format( amount ), res.getReservationId(), description );
        WebRequest requestSettings = jsonRequestFactory.createAddAirbnbPrepaidRefundRequest(
                bookingRoom.getId(), amount, description );
        doRequestErrorOnFailure( webClient, requestSettings, CloudbedsJsonResponse.class, null );
    }

    public static final String AIRBNB_SERVICE_FEE_ADJUST_NOTE = "Airbnb service fee -ronbot";
    public static final String AIRBNB_RESOLUTION_REFUND_DESCRIPTION = "Airbnb resolution adjustment -ronbot";

    /**
     * Voids voidable Manual room-revenue adjustments tagged with
     * {@link #AIRBNB_SERVICE_FEE_ADJUST_NOTE}.
     *
     * @return number of folio lines voided
     */
    public int voidAirbnbServiceFeeAdjustments( WebClient webClient, String reservationId ) throws IOException {
        List<TransactionRecord> voidable = listVoidableAirbnbServiceFeeAdjustments(
                getTransactionsByReservation( webClient, reservationId ) );
        int voided = 0;
        for ( TransactionRecord txn : voidable ) {
            voidAdjustment( webClient, reservationId, txn.getId() );
            voided++;
        }
        return voided;
    }

    /**
     * Voidable adjustment lines whose notes/description contain the Airbnb service-fee ronbot tag.
     */
    public static List<TransactionRecord> listVoidableAirbnbServiceFeeAdjustments(
            List<TransactionRecord> records ) {
        List<TransactionRecord> out = new ArrayList<>();
        if ( records == null ) {
            return out;
        }
        for ( TransactionRecord record : records ) {
            if ( record == null || record.isVoided() || false == record.isVoidable() ) {
                continue;
            }
            if ( false == "adjustment".equalsIgnoreCase( record.getType() ) ) {
                continue;
            }
            if ( StringUtils.containsIgnoreCase( record.getNotes(), AIRBNB_SERVICE_FEE_ADJUST_NOTE )
                    || StringUtils.containsIgnoreCase( record.getDescription(),
                            AIRBNB_SERVICE_FEE_ADJUST_NOTE ) ) {
                out.add( record );
            }
        }
        return out;
    }

    /**
     * Folio Adjust Charge → Manual room revenue. Pass a positive amount to write down Airbnb
     * commission without changing nightly rates (EVL stays on gross). Cloudbeds only accepts
     * positive values; they post as a negative credit on the folio.
     */
    public void addManualRoomRevenueAdjust( WebClient webClient, Reservation res, BigDecimal amount, String notes )
            throws IOException {
        if ( res.getBookingRooms() == null || res.getBookingRooms().isEmpty() ) {
            throw new MissingUserDataException( "Unable to find allocation to assign adjustment to!" );
        }
        BookingRoom bookingRoom = res.getBookingRooms().get( 0 );
        LOGGER.info( "Recording manual room revenue adjust of {} on reservation {} ({})",
                getCurrencyFormat().format( amount ), res.getReservationId(), notes );
        WebRequest requestSettings = jsonRequestFactory.createAddManualRoomRevenueAdjustRequest(
                res, bookingRoom.getId(), amount, notes,
                getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        doRequest( webClient, requestSettings );
    }

    /**
     * Voids a folio payment by Cloudbeds {@code payment_id} (MFD UI "Void Payment" for Terceiros /
     * Payment Recorded and similar). Looks up the folio line, checks it is still voidable, then
     * posts {@code connect/payment/add} with {@code transaction_type=Void}.
     *
     * @param webClient cloudbeds web client
     * @param reservationId reservation id
     * @param paymentId Cloudbeds payment id (not the folio transaction id)
     * @throws IOException on request failure
     */
    public void voidFolioPayment( WebClient webClient, String reservationId, String paymentId )
            throws IOException {
        if ( StringUtils.isBlank( paymentId ) ) {
            throw new MissingUserDataException( "payment_id is required to void a folio payment" );
        }
        TransactionRecord txn = findPaymentTransactionByPaymentId( webClient, reservationId, paymentId );
        if ( txn == null ) {
            throw new MissingUserDataException(
                    "No folio payment with payment_id " + paymentId + " on reservation " + reservationId );
        }
        if ( txn.isVoided() ) {
            LOGGER.info( "Payment {} on reservation {} is already voided; nothing to do",
                    paymentId, reservationId );
            return;
        }
        if ( false == txn.isVoidable() ) {
            throw new UnrecoverableFault(
                    "Payment " + paymentId + " on reservation " + reservationId + " cannot be voided" );
        }
        BigDecimal amount = txn.getPaidAsBigDecimal();
        if ( amount == null || amount.compareTo( BigDecimal.ZERO ) <= 0 ) {
            throw new UnrecoverableFault(
                    "Payment " + paymentId + " on reservation " + reservationId
                            + " has no positive paid amount to void: " + txn.getPaid() );
        }
        String paymentMethod = StringUtils.defaultIfBlank( txn.getPaymentType(), "Terceiros" );
        LOGGER.info( "Voiding folio payment {} ({} {}) on reservation {}",
                paymentId, getCurrencyFormat().format( amount ), paymentMethod, reservationId );
        WebRequest requestSettings = jsonRequestFactory.createVoidFolioPaymentRequest(
                reservationId, paymentId, amount, paymentMethod );
        doRequestErrorOnFailure( webClient, requestSettings, CloudbedsJsonResponse.class, null );
        LOGGER.info( "Voided folio payment {} on reservation {}", paymentId, reservationId );
    }

    /**
     * Finds a payment folio line by Cloudbeds payment id, or by folio transaction id when
     * {@code paymentOrTransactionId} matches {@link TransactionRecord#getId()}.
     */
    public TransactionRecord findPaymentTransactionByPaymentId( WebClient webClient, String reservationId,
            String paymentOrTransactionId ) throws IOException {
        if ( StringUtils.isBlank( paymentOrTransactionId ) ) {
            return null;
        }
        List<TransactionRecord> records = getTransactionsByReservation( webClient, reservationId );
        Optional<TransactionRecord> byPaymentId = records.stream()
                .filter( t -> "payment".equalsIgnoreCase( t.getType() ) )
                .filter( t -> paymentOrTransactionId.equals( t.getPaymentId() ) )
                .findFirst();
        if ( byPaymentId.isPresent() ) {
            return byPaymentId.get();
        }
        return records.stream()
                .filter( t -> "payment".equalsIgnoreCase( t.getType() ) )
                .filter( t -> paymentOrTransactionId.equals( t.getId() ) )
                .findFirst()
                .orElse( null );
    }

    /**
     * Registers an existing refund to the given reservation.
     * 
     * @param webClient web client instance to use
     * @param res cloudbeds reservation
     * @param amount amount to add
     * @param description description of payment
     * @throws IOException on page load failure
     */
    public void addRefund( WebClient webClient, Reservation res, BigDecimal amount, String description ) throws IOException {

        // first we need to find a "room" we're booking to
        // it doesn't actually map to a room, just an assigned guest
        // it doesn't even have to be an allocated room
        if ( res.getBookingRooms() == null || res.getBookingRooms().isEmpty() ) {
            throw new MissingUserDataException( "Unable to find allocation to assign payment to!" );
        }

        // just take the first one
        String bookingRoomId = res.getBookingRooms().get( 0 ).getId();
        WebRequest requestSettings = jsonRequestFactory.createAddRefundRequest(
                bookingRoomId, amount, description,
                getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        doRequestErrorOnFailure( webClient, requestSettings, CloudbedsJsonResponse.class, null );
    }

    /**
     * Processes (charges) a refund for the given reservation.
     * 
     * @param webClient web client instance to use
     * @param authTxn original transaction
     * @param bookingRoomId reservation room allocation to attach the refund to
     * @param amount amount to add
     * @param description description of payment
     * @throws IOException on page load failure
     */
    public void processRefund( WebClient webClient, TransactionRecord authTxn, String bookingRoomId,
            BigDecimal amount, String description ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createAddNewProcessRefundRequest(
                authTxn, amount, bookingRoomId, description );
        doRequestErrorOnFailure( webClient, requestSettings, CloudbedsJsonResponse.class, null );
    }

    /**
     * Adds a note to an existing reservation.
     * 
     * @param webClient web client instance to use
     * @param reservationId unique reservation ID
     * @param note note description to add
     * @throws IOException on page load failure
     */
    public void addNote( WebClient webClient, String reservationId, String note ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createAddNoteRequest(
                reservationId, note, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        LOGGER.info( "Adding note: " + note + " to reservation " + reservationId );
        doRequestErrorOnFailure( webClient, requestSettings, CloudbedsJsonResponse.class, null );
        queueBookingAssignmentEnrich( reservationId );
    }

    /**
     * Adds a note to an existing reservation.
     * 
     * @param webClient web client instance to use
     * @param reservationId unique reservation ID
     * @param note note description to add
     * @param fnOnSuccess something to run when response is successful (optional)
     * @throws IOException on page load failure
     */
    public void addNote( WebClient webClient, String reservationId, String note, BiConsumer<AddNoteResponse, String> fnOnSuccess ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createAddNoteRequest(
                reservationId, note, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        LOGGER.info( "Adding note: " + note + " to reservation " + reservationId );
        doRequestErrorOnFailure( webClient, requestSettings, AddNoteResponse.class, fnOnSuccess );
        queueBookingAssignmentEnrich( reservationId );
    }

    /**
     * Notes only reach {@code wp_lh_booking_assignment} via REST; heal won't re-fetch a booking
     * just because a note was added.
     */
    private void queueBookingAssignmentEnrich( String reservationId ) {
        if ( StringUtils.isBlank( reservationId ) ) {
            return;
        }
        try {
            if ( dao.hasBookingAssignmentEnrichJobForReservation( reservationId ) ) {
                return;
            }
            BookingAssignmentEnrichJob job = new BookingAssignmentEnrichJob();
            job.setStatus( JobStatus.submitted );
            job.setReservationId( reservationId );
            dao.insertJob( job );
        }
        catch ( RuntimeException e ) {
            LOGGER.warn( "Failed to queue BookingAssignmentEnrichJob for reservation " + reservationId, e );
        }
    }

    /**
     * Archives an existing note of a reservation. If the request was not successful, it will be
     * logged but no exception will be thrown.
     * 
     * @param webClient web client instance to use
     * @param reservationId unique reservation ID
     * @param noteId note to archive
     * @throws IOException on page load failure
     */
    public void archiveNote( WebClient webClient, String reservationId, String noteId ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createArchiveNoteRequest(
                reservationId, noteId, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        LOGGER.info( "Archiving note " + noteId + " for reservation " + reservationId );
        doRequest( webClient, requestSettings, CloudbedsJsonResponse.class, null, ( resp, jsonResp ) -> {
            LOGGER.error( "Failed to archive note: " + jsonResp );
        } );
    }

    /**
     * Adds a note to a reservation and then immediately archives it.
     * 
     * @param webClient web client instance to use
     * @param reservationId unique reservation ID
     * @param note note to add
     * @throws IOException on page load failure
     */
    public void addArchivedNote( WebClient webClient, String reservationId, String note ) throws IOException {
        addNote( webClient, reservationId, note, ( resp, jsonResp ) -> {
            LOGGER.info( "Response: " + jsonResp );
            try {
                archiveNote( webClient, reservationId, resp.getId() );
            }
            catch ( IOException ex ) {
                LOGGER.error( "Failed to archive note.", ex );
            }
        } );
    }

    /**
     * Sets the status of the reservation to "canceled".
     * 
     * @param webClient web client instance to use
     * @param reservationId unique reservation ID
     * @throws IOException on page load failure
     */
    public void cancelBooking( WebClient webClient, String reservationId ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createCancelReservationRequest( reservationId,
                getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        LOGGER.info( "Canceling reservation " + reservationId );
        doRequestErrorOnFailure( webClient, requestSettings, CloudbedsJsonResponse.class, null );
    }

    /**
     * Adds a payment card to an existing reservation.
     * 
     * @param webClient web client instance to use
     * @param reservationId unique reservation ID
     * @param cardDetails card to add
     * @throws IOException on page load failure
     */
    public void addCardDetails( WebClient webClient, String reservationId, CardDetails cardDetails ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createAddCreditCardRequest( reservationId, cardDetails );
        LOGGER.info( "Adding credit card details for reservation " + reservationId );
        doRequestErrorOnFailure( webClient, requestSettings, CloudbedsJsonResponse.class, null );
    }

    /**
     * Updates the guest email on a reservation (full guest payload; only email changes).
     *
     * @param webClient
     * @param reservationId Cloudbeds reservation id
     * @param guestId guest / customer id
     * @param email new email address
     * @throws IOException on failure
     */
    public void updateGuestReservationEmail( WebClient webClient, String reservationId, String guestId, String email )
            throws IOException {
        WebRequest findGuest = jsonRequestFactory.createFindGuestByIdRequest( guestId );
        JsonObject findResp = doRequest( webClient, findGuest );
        JsonObject guestJson = findResp.getAsJsonObject( "data" ).getAsJsonObject( "guest" );

        JsonObject data = new JsonObject();
        data.addProperty( "guestId", guestId );
        data.addProperty( "firstName", guestJsonString( guestJson, "firstName", "first_name" ) );
        data.addProperty( "lastName", guestJsonString( guestJson, "lastName", "last_name" ) );
        data.addProperty( "email", email );
        data.addProperty( "phone", guestJsonString( guestJson, "phone" ) );
        data.addProperty( "cellPhone", guestJsonString( guestJson, "cellPhone", "cell_phone" ) );
        data.addProperty( "birthday", guestJsonString( guestJson, "birthday" ) );
        String gender = guestJsonString( guestJson, "gender" );
        data.addProperty( "gender", StringUtils.isBlank( gender ) ? "N/A" : gender );
        data.addProperty( "companyName", guestJsonString( guestJson, "companyName", "company_name" ) );
        data.addProperty( "address1", guestJsonString( guestJson, "address1" ) );
        data.addProperty( "address2", guestJsonString( guestJson, "address2" ) );
        data.addProperty( "city", guestJsonString( guestJson, "city" ) );
        data.addProperty( "country", guestJsonString( guestJson, "country" ) );
        data.addProperty( "state", guestJsonString( guestJson, "state" ) );
        data.addProperty( "zip", guestJsonString( guestJson, "zip" ) );
        String documentType = guestJsonString( guestJson, "documentType", "document_type" );
        data.addProperty( "documentType", StringUtils.isBlank( documentType ) ? "na" : documentType );
        data.addProperty( "documentIssueDate", guestJsonString( guestJson, "documentIssueDate", "document_issue_date" ) );
        data.addProperty( "documentIssuingCountry",
                guestJsonString( guestJson, "documentIssuingCountry", "document_issuing_country" ) );
        data.addProperty( "documentExpirationDate",
                guestJsonString( guestJson, "documentExpirationDate", "document_expiration_date" ) );
        data.add( "customFields", new JsonArray() );
        data.add( "requirementsData", new JsonObject() );
        data.addProperty( "sourceOfChange", "reservation" );

        LOGGER.info( "Updating guest {} email on reservation {} to {}", guestId, reservationId, email );
        WebRequest requestSettings = jsonRequestFactory.createUpdateGuestReservationRequest(
                reservationId, data.toString(), getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        doRequestErrorOnFailure( webClient, requestSettings, CloudbedsJsonResponse.class, null );
    }

    private static String guestJsonString( JsonObject guest, String... keys ) {
        for ( String key : keys ) {
            if ( guest.has( key ) && false == guest.get( key ).isJsonNull() ) {
                return StringUtils.defaultString( guest.get( key ).getAsString() );
            }
        }
        return "";
    }

    /**
     * Returns the email delivery log for a reservation.
     */
    public JsonObject getEmailDeliveryLog( WebClient webClient, String reservationId ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createGetEmailDeliveryLogRequest(
                reservationId, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        return doRequest( webClient, requestSettings );
    }

    /**
     * Returns a single email body from the delivery log.
     */
    public JsonObject getEmailView( WebClient webClient, String emailId ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createGetEmailViewRequest( emailId );
        return doRequest( webClient, requestSettings );
    }

    /**
     * Polls the reservation email log for the latest card authentication email sent at or after
     * {@code notBefore} and returns its Stripe/Cloudbeds approve URL.
     * <p>
     * Cloudbeds {@code event_date} is minute-precision ({@code dd/MM/yyyy hh:mm a}); {@code notBefore}
     * is truncated to the minute so a card add in the same minute as the email is still matched.
     * <p>
     * The Approve button may link directly to {@code .../payment/request/.../approve}, or to a
     * combined request page ({@code .../payment/request/{id}/{uuid}}) that then requires a second
     * Approve click.
     *
     * @param webClient
     * @param reservationId
     * @param notBefore ignore auth emails with {@code event_date} before this time (local/server time)
     * @return non-blank approve URL
     * @throws IOException if not found within the poll window
     */
    public String findLatestCardAuthApproveUrl( WebClient webClient, String reservationId, LocalDateTime notBefore )
            throws IOException {
        final DateTimeFormatter EVENT_DATE = DateTimeFormatter.ofPattern( "dd/MM/yyyy hh:mm a", Locale.ENGLISH );
        final LocalDateTime notBeforeMinute = notBefore.truncatedTo( ChronoUnit.MINUTES );
        final int maxAttempts = 15;
        final int sleepSeconds = 2;
        IOException lastError = null;
        for ( int attempt = 1 ; attempt <= maxAttempts ; attempt++ ) {
            try {
                JsonObject log = getEmailDeliveryLog( webClient, reservationId );
                JsonArray rows = log.getAsJsonArray( "aaData" );
                if ( rows != null ) {
                    for ( JsonElement elem : rows ) {
                        JsonObject row = elem.getAsJsonObject();
                        String subject = row.has( "subject" ) && false == row.get( "subject" ).isJsonNull()
                                ? row.get( "subject" ).getAsString() : "";
                        if ( false == subject.startsWith( "Authenticate your card" ) ) {
                            continue;
                        }
                        if ( false == row.has( "event_date" ) || row.get( "event_date" ).isJsonNull() ) {
                            continue;
                        }
                        LocalDateTime eventDate = LocalDateTime.parse( row.get( "event_date" ).getAsString(), EVENT_DATE );
                        if ( eventDate.isBefore( notBeforeMinute ) ) {
                            LOGGER.info( "Skipping stale card auth email id={} event_date={} (before {})",
                                    row.has( "email_id" ) ? row.get( "email_id" ).getAsString() : "?",
                                    eventDate, notBeforeMinute );
                            continue;
                        }
                        String emailId = row.get( "email_id" ).getAsString();
                        LOGGER.info( "Found card auth email id={} subject={} event_date={}", emailId, subject, eventDate );
                        JsonObject view = getEmailView( webClient, emailId );
                        if ( view.get( "email" ) == null || false == view.get( "email" ).isJsonObject() ) {
                            throw new IOException( "email_view missing email for id=" + emailId );
                        }
                        String message = view.getAsJsonObject( "email" ).get( "message" ).getAsString();
                        String approveUrl = extractCardAuthApproveUrl( message );
                        if ( approveUrl != null ) {
                            LOGGER.info( "Extracted 3DS approve URL: {}", approveUrl );
                            return approveUrl;
                        }
                        throw new IOException( "No approve link in card auth email id=" + emailId );
                    }
                }
                lastError = new IOException( "No Authenticate your card email yet for reservation " + reservationId
                        + " since " + notBeforeMinute );
            }
            catch ( IOException ex ) {
                lastError = ex;
            }
            LOGGER.info( "Waiting for card auth email (attempt {}/{}): {}", attempt, maxAttempts,
                    lastError == null ? "" : lastError.getMessage() );
            sleepQuietly( sleepSeconds );
        }
        throw lastError != null ? lastError
                : new IOException( "Timed out waiting for card auth email on reservation " + reservationId );
    }

    /**
     * Extracts the Cloudbeds payment-request URL from the Approve button in a card-auth email body.
     *
     * @param html email HTML (or JSON-escaped HTML)
     * @return URL, or {@code null} if not found
     */
    static String extractCardAuthApproveUrl( String html ) {
        if ( StringUtils.isBlank( html ) ) {
            return null;
        }
        String unescaped = html.replace( "\\/", "/" );
        Matcher m = Pattern.compile(
                "href=\"(https://[^\"]+/payment/request/[^\"]+)\"[^>]*>\\s*Approve",
                Pattern.CASE_INSENSITIVE ).matcher( unescaped );
        return m.find() ? m.group( 1 ) : null;
    }

    private void sleepQuietly( int seconds ) {
        try {
            Thread.sleep( seconds * 1000L );
        }
        catch ( InterruptedException e ) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Sends a source lookup request to the server.
     * 
     * @param webClient web client instance to use
     * @param sourceNames names of booking source to search for (non-null)
     * @return comma-delimited list of matching source ids
     * @throws IOException
     */
    public String lookupBookingSourceIds( WebClient webClient, String... sourceNames ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createReservationSourceLookupRequest( getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        JsonObject jobject = doRequest( webClient, requestSettings );
        
        // drill down to each of the 3rd party OTAs matching the given source(s)
        List<String> sourceIds = StreamSupport.stream(
                jobject.get( "result" ).getAsJsonArray().spliterator(), false )
                .filter( o -> "OTA".equals( o.getAsJsonObject().get( "text" ).getAsString() ) )
                .flatMap( o -> StreamSupport.stream(
                        o.getAsJsonObject().get( "children" ).getAsJsonArray().spliterator(), false ) )
                .filter( p -> Arrays.asList( sourceNames ).contains( p.getAsJsonObject().get( "text" ).getAsString() ) )
                .map( o -> o.getAsJsonObject().get( "li_attr" ).getAsJsonObject().get( "data-source-id" ).getAsString() )
                .collect( Collectors.toList() );
        
        if ( sourceIds.size() != sourceNames.length ) {
            throw new IOException( "Mismatch on booking source lookup: found source ids " + sourceIds + " for sources " + Arrays.toString( sourceNames ) );
        }
        if ( sourceIds.isEmpty() ) {
            throw new IOException( "Unable to find sources for " + Arrays.toString( sourceNames ) );
        }
        return sourceIds.stream().collect( Collectors.joining( "," ) );
    }

    /**
     * Returns cached calendar WebSocket sub-source ids for BDC and Agoda / Priceline (inclusive tax).
     *
     * @param webClient web client instance to use
     * @return non-null, unmodifiable set of sub-source ids (middle segment of {@code data-source-id})
     * @throws IOException on lookup failure
     */
    public Set<String> lookupInclusiveTaxSubSourceIds( WebClient webClient ) throws IOException {
        try {
            return inclusiveTaxSubSourceIdCache.get( getPropertyId(), new Callable<Set<String>>() {
                @Override
                public Set<String> call() throws Exception {
                    String lookup = lookupBookingSourceIds( webClient,
                            EdinburghVisitorLevyBookingCriteria.INCLUSIVE_TAX_SOURCE_NAMES );
                    Set<String> ids = NonRefundableBookingCriteria.parseSubSourceIds( lookup );
                    LOGGER.info( "Resolved inclusive-tax booking sub-source ids: {}", ids );
                    return Collections.unmodifiableSet( ids );
                }
            } );
        }
        catch ( ExecutionException ex ) {
            throw new IOException( ex );
        }
    }

    /**
     * Returns cached calendar WebSocket sub-source ids for non-refundable hotel-collect OTAs.
     *
     * @param webClient web client instance to use
     * @return non-null, unmodifiable set of sub-source ids (middle segment of {@code data-source-id})
     * @throws IOException on lookup failure
     */
    public Set<String> lookupNonRefundableSubSourceIds( WebClient webClient ) throws IOException {
        try {
            return nonRefundableSubSourceIdCache.get( getPropertyId(), new Callable<Set<String>>() {
                @Override
                public Set<String> call() throws Exception {
                    String lookup = lookupBookingSourceIds( webClient,
                            NonRefundableBookingCriteria.ELIGIBLE_SOURCE_NAMES );
                    Set<String> ids = NonRefundableBookingCriteria.parseSubSourceIds( lookup );
                    LOGGER.info( "Resolved eligible non-refundable booking sub-source ids: {}", ids );
                    return Collections.unmodifiableSet( ids );
                }
            } );
        }
        catch ( ExecutionException ex ) {
            throw new IOException( ex );
        }
    }

    /**
     * Sub-source ids for Hostelworld channel-collect (Pay Now) sources used on calendar WebSocket events.
     */
    public Set<String> lookupHostelworldPayNowSubSourceIds( WebClient webClient ) throws IOException {
        try {
            return hostelworldPayNowSubSourceIdCache.get( getPropertyId(), new Callable<Set<String>>() {
                @Override
                public Set<String> call() throws Exception {
                    String lookup = lookupBookingSourceIds( webClient,
                            HostelworldPayNowPaymentCriteria.ELIGIBLE_SOURCE_NAMES );
                    Set<String> ids = HostelworldPayNowPaymentCriteria.parseSubSourceIds( lookup );
                    LOGGER.info( "Resolved Hostelworld Pay Now booking sub-source ids: {}", ids );
                    return Collections.unmodifiableSet( ids );
                }
            } );
        }
        catch ( ExecutionException ex ) {
            throw new IOException( ex );
        }
    }

    /**
     * Sub-source ids for Airbnb (API) channel-collect sources used on calendar WebSocket events.
     */
    public Set<String> lookupAirbnbPrepaidSubSourceIds( WebClient webClient ) throws IOException {
        try {
            return airbnbPrepaidSubSourceIdCache.get( getPropertyId(), new Callable<Set<String>>() {
                @Override
                public Set<String> call() throws Exception {
                    String lookup = lookupBookingSourceIds( webClient,
                            AirbnbPrepaidPaymentCriteria.ELIGIBLE_SOURCE_NAMES );
                    Set<String> ids = AirbnbPrepaidPaymentCriteria.parseSubSourceIds( lookup );
                    LOGGER.info( "Resolved Airbnb prepaid booking sub-source ids: {}", ids );
                    return Collections.unmodifiableSet( ids );
                }
            } );
        }
        catch ( ExecutionException ex ) {
            throw new IOException( ex );
        }
    }

    /**
     * Sub-source ids for Booking.com channel-collect (prepaid VCC) sources used on calendar
     * WebSocket events.
     */
    public Set<String> lookupBookingComPrepaidSubSourceIds( WebClient webClient ) throws IOException {
        try {
            return bookingComPrepaidSubSourceIdCache.get( getPropertyId(), new Callable<Set<String>>() {
                @Override
                public Set<String> call() throws Exception {
                    String lookup = lookupBookingSourceIds( webClient,
                            BookingComPrepaidChargeCriteria.ELIGIBLE_SOURCE_NAMES );
                    Set<String> ids = BookingComPrepaidChargeCriteria.parseSubSourceIds( lookup );
                    LOGGER.info( "Resolved Booking.com prepaid booking sub-source ids: {}", ids );
                    return Collections.unmodifiableSet( ids );
                }
            } );
        }
        catch ( ExecutionException ex ) {
            throw new IOException( ex );
        }
    }
    
    /**
     * Get all reservations with the given booking sources.
     * 
     * @param webClient web client instance to use
     * @param checkinDateStart checkin date (inclusive)
     * @param checkinDateEnd checkin date (inclusive)
     * @param bookedDateStart booked date (inclusive)
     * @param bookedDateEnd booked date (inclusive)
     * @param sourceNames comma-delimited list of booking source(s)
     * @return non-null list of reservations
     * @throws IOException
     */
    public List<Reservation> getReservationsForBookingSources( WebClient webClient,
            LocalDate checkinDateStart, LocalDate checkinDateEnd, 
            LocalDate bookedDateStart, LocalDate bookedDateEnd, String ... sourceNames ) throws IOException {
        return getReservationList( webClient, new ReservationListFilter()
                .checkinDate( checkinDateStart, checkinDateEnd )
                .bookedDate( bookedDateStart, bookedDateEnd )
                .sourceIds( lookupBookingSourceIds( webClient, sourceNames ) ) )
                        .stream()
                        .map( c -> getReservationRetry( webClient, c.getId() ) )
                        .collect( Collectors.toList() );
    }

    /**
     * Get all cancelled reservations with the given booking sources.
     * 
     * @param webClient web client instance to use
     * @param checkinDateStart checkin date (inclusive)
     * @param checkinDateEnd checkin date (inclusive)
     * @param cancelDateStart cancellation date (inclusive)
     * @param cancelDateEnd cancellation date (inclusive)
     * @param sourceNames comma-delimited list of booking source(s)
     * @return non-null list of reservations
     * @throws IOException
     */
    public List<Reservation> getCancelledReservationsForBookingSources( WebClient webClient,
            LocalDate checkinDateStart, LocalDate checkinDateEnd, LocalDate cancelDateStart, 
            LocalDate cancelDateEnd, String ... sourceNames ) throws IOException {
        String bookingSourceIds = lookupBookingSourceIds( webClient, sourceNames );
        String billingPortalId = getBillingPortalId( webClient );
        String frontVersion = getFrontVersion( webClient );
        return getCustomers( webClient, start -> jsonRequestFactory.createGetCancelledReservationsRequestByBookingSource(
                checkinDateStart, checkinDateEnd, cancelDateStart, cancelDateEnd,
                bookingSourceIds, start, billingPortalId, frontVersion ) )
                        .stream()
                        .map( c -> getReservationRetry( webClient, c.getId() ) )
                        .collect( Collectors.toList() );
    }

    /**
     * Does an AUTHORIZE/CAPTURE for the given booking for the amount given.
     * 
     * @param webClient web client instance to use
     * @param reservationId unique CB reservation
     * @param cardId the card id to charge against
     * @param amount how much
     * @throws IOException
     */
    @Deprecated // use 1-step process rather than 2-step auth/capture
    public void chargeCardForBooking( WebClient webClient, String reservationId, String cardId, BigDecimal amount ) throws IOException {

        // AUTHORIZE
        LOGGER.info( "Begin AUTHORIZE for reservation " + reservationId + " for " + getCurrencyFormat().format( amount ) );
        WebRequest requestSettings = jsonRequestFactory.createAuthorizeCreditCardRequest(
                reservationId, cardId, amount );

        Page redirectPage = webClient.getPage( requestSettings );
        LOGGER.debug( redirectPage.getWebResponse().getContentAsString() );

        JsonElement jelement = fromJson( redirectPage.getWebResponse().getContentAsString(), JsonElement.class );
        if ( jelement == null || false == jelement.getAsJsonObject().get( "success" ).getAsBoolean() ) {
            LOGGER.error( redirectPage.getWebResponse().getContentAsString() );
            addNote( webClient, reservationId, "Failed to AUTHORIZE booking: " +
                    jelement.getAsJsonObject().get( "message" ).getAsString() );
            throw new PaymentNotAuthorizedException( "Failed to AUTHORIZE booking.", redirectPage.getWebResponse() );
        }

        // CAPTURE
        LOGGER.info( "Begin CAPTURE for reservation " + reservationId  + " for " + getCurrencyFormat().format( amount ) );
        requestSettings = jsonRequestFactory.createCaptureCreditCardRequest(
                reservationId, cardId, amount );

        redirectPage = webClient.getPage( requestSettings );
        LOGGER.debug( redirectPage.getWebResponse().getContentAsString() );

        jelement = fromJson( redirectPage.getWebResponse().getContentAsString(), JsonElement.class );
        if ( jelement == null || false == jelement.getAsJsonObject().get( "success" ).getAsBoolean() ) {
            LOGGER.error( redirectPage.getWebResponse().getContentAsString() );
            addNote( webClient, reservationId, "Failed to CAPTURE booking: " +
                    jelement.getAsJsonObject().get( "message" ).getAsString() );
            throw new PaymentNotAuthorizedException( "Failed to CAPTURE booking.", redirectPage.getWebResponse() );
        }
    }
    
    /**
     * Attempts to charge using the most recent card on the given booking.
     * 
     * @param webClient web client instance to use
     * @param res CB reservation
     * @param amount how much
     * @throws IOException
     * @throws PaymentPendingException in card requires 3DS authorization
     * @throws RecordPaymentFailedException if card declined
     */
    public void chargeCardForBooking( WebClient webClient, Reservation res, BigDecimal amount )
            throws IOException, PaymentPendingException, RecordPaymentFailedException {
        LOGGER.info( "Begin PROCESS CHARGE for reservation " + res.getReservationId()  + " for " + getCurrencyFormat().format( amount ) );
        WebRequest requestSettings = jsonRequestFactory.createAddNewProcessPaymentRequest( res.getBookingRooms().get( 0 ).getId(),
                res.getCreditCardId(), amount, "Autocharging -RONBOT" );
        doRequest( webClient, requestSettings, AddPaymentResponse.class,
                (resp, jsonResp) -> {
                    // 2021-03-19: success when charge from Stripe is incomplete??
                    LOGGER.info( "Cloudbeds response: " + jsonResp );
                    if ( false == "successful".equals( resp.getData().getStatus() ) || Boolean.TRUE.equals( resp.getData().getRequiresAuthentication() ) ) {
                        throw new PaymentPendingException( "Attempt to charge but status is not successful or requires authentication." );
                    }
                },
                (resp, jsonResp) -> {
                    LOGGER.error( "Failed to charge booking. " + jsonResp );
                    try {
                        addNote( webClient, res.getReservationId(), "Failed to charge booking: " + resp.getStatusMessage() );
                    }
                    catch ( IOException e ) {
                        LOGGER.error( "Failed to add note for failed charge..." );
                    }
                    throw new RecordPaymentFailedException( "Failed to charge booking: " + resp.getStatusMessage() );
                } );
    }

    public Guest getGuestById( WebClient webClient, String guestId ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createFindGuestByIdRequest( guestId );
        JsonObject jobject = doRequest( webClient, requestSettings );
        JsonObject guest = jobject.get( "data" ).getAsJsonObject().get( "guest" ).getAsJsonObject();
        return gsonIdentity.fromJson( guest, Guest.class );
    }

    public String getBillingPortalId( WebClient webClient ) throws IOException {
        JsonObject jobject = getPropertyContent( webClient );
        return jobject.get( "billing_portal_id" ).getAsString();
    }

    public String getFrontVersion( WebClient webClient ) throws IOException {
        JsonObject jobject = getRemoteEntries( webClient );
        return jobject.get( "mfd-core" ).getAsString();
    }

    /**
     * Adds a reservation. I assume you know what you need to pass in here.
     * 
     * @param webClient
     * @param jsonData reservation data
     * @returns response
     * @throws IOException
     */
    public JsonObject addReservation( WebClient webClient, String jsonData ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createAddReservationRequest( jsonData );
        return doRequest( webClient, requestSettings );
    }

    /**
     * Sends a ping request to the server.
     * 
     * @param webClient web client instance to use
     * @throws IOException
     */
    public void ping( WebClient webClient ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createPingRequest();
        doRequest( webClient, requestSettings );
    }

    /**
     * Goes to the given page.
     * 
     * @param webClient web client instance to use
     * @param pageURL URL
     * @return non-null page
     * @throws IOException on i/o error
     */
    public HtmlPage navigateToPage( WebClient webClient, String pageURL ) throws IOException {
        // attempt to go the page directly using the current credentials
        HtmlPage nextPage = webClient.getPage( pageURL );
        if ( nextPage.getUrl().getPath().endsWith( "/login" ) ) {
            throw new UnrecoverableFault( "Login to Cloudbeds failed. Has the password changed?" );
        }
        return nextPage;
    }

    /**
     * Returns the activity log for the given reservation (newest first).
     * 
     * @param webClient web client instance to use
     * @param identifier the cloudbeds unique id (under the reservation name)
     * @return list of activity log entries
     * @throws IOException
     */
    public List<ActivityLogEntry> getActivityLog( WebClient webClient, String identifier ) throws IOException {
        String billingPortalId = getBillingPortalId( webClient );
        String frontVersion = getFrontVersion( webClient );
        return ActivityLogParser.parse( DataTablesPaging.fetchAllRows( start -> doRequest( webClient,
                jsonRequestFactory.createGetActivityLog( identifier, start, billingPortalId, frontVersion ) ) ) );
    }

    /**
     * Returns the property-wide activity log between the given times. Entry timestamps are UTC.
     * 
     * @param webClient web client instance to use
     * @param from start of window (inclusive, on a half-hour boundary)
     * @param to end of window (on a half-hour boundary)
     * @return list of activity log entries (an entry logged exactly on a half-hour boundary may appear twice)
     * @throws IOException
     * @throws IllegalArgumentException if from/to are not on a half-hour boundary
     */
    public List<ActivityLogEntry> getActivityLog( WebClient webClient, Instant from, Instant to ) throws IOException {
        String billingPortalId = getBillingPortalId( webClient );
        String frontVersion = getFrontVersion( webClient );
        return ActivityLogParser.parse( DataTablesPaging.fetchActivityLogRows( ( f, t, start ) -> doRequest( webClient,
                jsonRequestFactory.createGetPropertyActivityLog( f, t, start, billingPortalId, frontVersion ) ), from, to ) );
    }
    
    /**
     * Retrieves the given email template.
     * @param webClient web client instance to use
     * @param templateId email template id
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getEmailTemplate( WebClient webClient, String templateId ) throws IOException {
        WebRequest requestSettings = jsonRequestFactory.createGetEmailTemplate( templateId, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        JsonObject jobject = doRequest( webClient, requestSettings );

        EmailTemplateInfo template = new EmailTemplateInfo();
        JsonObject elem = jobject.get( "email_template" ).getAsJsonObject();
        template.setId( elem.get( "id" ).getAsString() );
        template.setEmailType( elem.get( "email_type" ).getAsString() );
        template.setDesignType( elem.get( "design_type" ).getAsString() );
        template.setTemplateName( elem.get( "template_name" ).getAsString() );
        template.setSendFromAddress( elem.get( "send_from" ).getAsString() );
        template.setSubject( elem.get( "subject" ).getAsString() );
        template.setEmailBody( elem.get( "email_body" ).getAsString() );
        if ( ! elem.get( "top_image" ).isJsonNull() ) {
            elem = elem.get( "top_image" ).getAsJsonObject();
            template.setTopImageId( elem.get( "original_id" ).getAsString() );
            template.setTopImageSrc( elem.get( "original_src" ).getAsString() );
            template.setTopImageAlign( elem.get( "image_align" ).getAsString() );
        }
        return template;
    }

    /**
     * Retrieves the Hostelworld late cancellation email template.
     * 
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getHostelworldLateCancellationEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_HWL_CANCELLATION_CHARGE );
    }

    /**
     * Retrieves the non-refundable charged successful email template.
     * 
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getNonRefundableSuccessfulEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_NON_REFUNDABLE_CHARGE_SUCCESSFUL );
    }

    /**
     * Retrieves the non-refundable charged declined email template.
     * 
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getNonRefundableDeclinedEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_NON_REFUNDABLE_CHARGE_DECLINED );
    }

    /**
     * Retrieves the final-warning email template after a second non-refundable charge decline.
     *
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getNonRefundableDeclinedFinalWarningEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_NON_REFUNDABLE_CHARGE_DECLINED_FINAL_WARNING );
    }

    /**
     * Retrieves the Stripe confirmation email template.
     * 
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getStripePaymentConfirmationEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_STRIPE_PAYMENT_CONFIRMATION );
    }

    /**
     * Retrieves the deposit successfully charged email template.
     * 
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getDepositChargeSuccessfulEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_DEPOSIT_CHARGE_SUCCESSFUL );
    }

    /**
     * Retrieves the refund successfully charged email template.
     * 
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getRefundSuccessfulEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_REFUND_PROCESSED );
    }

    /**
     * Retrieves the covid prestay email template.
     * 
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getCovidPrestayEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_COVID_PRESTAY );
    }

    /**
     * Retrieves the group booking approval required email template.
     * 
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getGroupBookingApprovalRequiredEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_GROUP_BOOKING_APPROVAL_REQUIRED );
    }

    /**
     * Retrieves the group booking approval required email template for PREPAID bookings.
     * 
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getGroupBookingApprovalRequiredPrepaidEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_GROUP_BOOKING_APPROVAL_REQUIRED_PREPAID );
    }

    /**
     * Retrieves the group booking payment reminder email template.
     * 
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getGroupBookingPaymentReminderEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_GROUP_BOOKING_PAYMENT_REMINDER );
    }

    /**
     * Retrieves the guest registration request email template.
     *
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getGuestRegistrationRequestEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_GUEST_REGISTRATION_REQUEST );
    }

    /**
     * Retrieves the deposit charge declined email template.
     * 
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getDepositChargeDeclinedEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_DEPOSIT_CHARGE_DECLINED );
    }

    /**
     * Retrieves the payment link email template.
     * 
     * @param webClient web client instance to use
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo getPaymentLinkEmailTemplate( WebClient webClient ) throws IOException {
        return fetchEmailTemplate( webClient, TEMPLATE_PAYMENT_LINK );
    }

    /**
     * Retrieves an email template.
     * 
     * @param webClient web client instance to use
     * @param templateName name of template
     * @return non-null email template
     * @throws IOException
     */
    public EmailTemplateInfo fetchEmailTemplate( WebClient webClient, String templateName ) throws IOException {

        try {
            // retrieve from cache; entry expires after 5 minutes without access
            return emailTemplateCache.get( templateName, new Callable<EmailTemplateInfo>() {
                @Override
                public EmailTemplateInfo call() throws Exception {
                    Optional<JsonElement> emailTemplate = StreamSupport.stream(
                            getPropertyContent( webClient ).get( "email_templates" ).getAsJsonArray().spliterator(),
                            false )
                            .filter( t -> templateName.equals( t.getAsJsonObject().get( "template_name" ).getAsString() ) )
                            .findFirst();

                    if ( false == emailTemplate.isPresent() ) {
                        throw new MissingUserDataException( "Failed to retrieve email template" );
                    }

                    String emailTemplateId = emailTemplate.get().getAsJsonObject().get( "email_template_id" ).getAsString();
                    LOGGER.info( "Found " + templateName + " email template id: " + emailTemplateId );

                    return getEmailTemplate( webClient, emailTemplateId );
                }
            } );
        }
        catch ( ExecutionException ex ) {
            throw new IOException( ex );
        }
    }

    /**
     * Retrieves the most recent time the email template was used to send an email to a guest for
     * the given booking.
     * 
     * @param webClient web client instance to use
     * @param reservationId ID of reservation
     * @param templateName name of template
     * @return non-null email template
     * @throws IOException
     */
    public Optional<LocalDateTime> getEmailLastSentDate( WebClient webClient, String reservationId, String templateName ) throws IOException {

        WebRequest requestSettings = jsonRequestFactory.createGetEmailDeliveryLogRequest( reservationId, getBillingPortalId( webClient ), getFrontVersion( webClient ) );
        JsonObject jobject = doRequest( webClient, requestSettings );

        final DateTimeFormatter DD_MM_YYYY_HH_MM = DateTimeFormatter.ofPattern( "dd/MM/yyyy hh:mm a" );
        return StreamSupport.stream( jobject.get( "aaData" )
                .getAsJsonArray().spliterator(), false )
                .filter( e -> false == e.getAsJsonObject().get( "template" ).isJsonNull() )
                .filter( e -> templateName.equals( e.getAsJsonObject().get( "template" ).getAsString() ) )
                .map( e -> LocalDateTime.parse( e.getAsJsonObject().get( "event_date" ).getAsString(), DD_MM_YYYY_HH_MM ) )
                .findFirst();
    }

    /**
     * Sends an email from a booking from an email template.
     * 
     * @param webClient
     * @param template email template
     * @param res reservation to send from
     * @param emailTo email recipient (overrides reservation email)
     * @param transformBodyFn and transformation on the email body
     * @param token the solved recaptcha token
     * @throws IOException
     */
    public void sendEmailFromTemplate( WebClient webClient, EmailTemplateInfo template, Reservation res,
            String emailTo, Function<String, String> transformBodyFn, String token ) throws IOException {

        WebRequest requestSettings = jsonRequestFactory.createSendCustomEmail(
                template, res.getIdentifier(), res.getCustomerId(), res.getReservationId(),
                emailTo, transformBodyFn, token );
        doRequest( webClient, requestSettings );
    }

    /**
     * Retrieves the property info.
     * 
     * @param webClient web client instance to use
     * @returns parsed JSON response
     * @throws IOException
     */
    public JsonObject getPropertyContent( WebClient webClient ) throws IOException {
        long now = System.currentTimeMillis();
        long timeoutMs = TimeUnit.MINUTES.toMillis( EMAIL_TEMPLATE_CACHE_TIMEOUT_MINUTES );
        if ( propertyContent == null || ( now - propertyContentLoadedAtMs ) > timeoutMs ) {
            synchronized ( propertyContentLock ) {
                now = System.currentTimeMillis();
                if ( propertyContent == null || ( now - propertyContentLoadedAtMs ) > timeoutMs ) {
                    propertyContent = doRequest( webClient, jsonRequestFactory.createGetPropertyContent() );
                    propertyContentLoadedAtMs = System.currentTimeMillis();
                }
            }
        }
        return propertyContent;
    }

    /**
     * Retrieves the current backend version numbers for cloudbeds.
     * @param webClient
     * @return
     * @throws IOException
     */
    public JsonObject getRemoteEntries( WebClient webClient ) throws IOException {
        if ( remoteEntries == null ) {
            remoteEntries = doRequest( webClient, jsonRequestFactory.createRemoteEntriesRequest() );
        }
        return remoteEntries;
    }

    /**
     * Deserialize json into object. Logs if RuntimeException is thrown.
     * 
     * @param json JSON string
     * @param clazz
     * @return deserialized object (nullable)
     */
    public <T> T fromJson( String json, Class<T> clazz ) {
        try {
            return gson.fromJson( json, clazz );
        }
        catch ( RuntimeException ex ) {
            LOGGER.error( json );
            LOGGER.error( "Error attempting to parse JSON", ex );
            throw ex;
        }
    }

    /**
     * Same as {@link #doRequest(WebClient, WebRequest, Class, BiConsumer, BiConsumer)} but throws
     * an exception on failure.
     * 
     * @param <T> expected response type
     * @param webClient
     * @param req requested type
     * @param clazz expected response type
     * @param fnOnSuccess something to run when response is successful (optional)
     * @return parsed response
     * @throws IOException
     */
    private <T extends CloudbedsJsonResponse> T doRequestErrorOnFailure( WebClient webClient, WebRequest req, Class<T> clazz, BiConsumer<T, String> fnOnSuccess ) throws IOException {
        return doRequest( webClient, req, clazz, fnOnSuccess, ( resp, jsonResp ) -> {
            LOGGER.error( "Response: " + jsonResp );
            throw new UnrecoverableFault( "Failed operation on: " + req.getUrl() );
        } );
    }

    /**
     * Perform a web request and return the (parsed) JSON response as the given type.
     * 
     * @param <T> expected response type
     * @param webClient
     * @param req requested type
     * @param clazz expected response type
     * @param fnOnSuccess something to run when response is successful (optional)
     * @param fnOnError something to run when response fails (optional)
     * @return parsed response
     * @throws IOException
     */
    private <T extends CloudbedsJsonResponse> T doRequest( WebClient webClient, WebRequest req, Class<T> clazz, BiConsumer<T, String> fnOnSuccess, BiConsumer<T, String> fnOnError ) throws IOException {
        Page redirectPage = webClient.getPage( req );
        LOGGER.debug( redirectPage.getWebResponse().getContentAsString() );
        LOGGER.debug( "Response status {}: {}",
                redirectPage.getWebResponse().getStatusCode(),
                redirectPage.getWebResponse().getStatusMessage() );

        T response = fromJson( redirectPage.getWebResponse().getContentAsString(), clazz );
        if ( response != null && false == response.isSuccess() && StringUtils.isNotBlank( response.getVersion() )
                && false == response.getVersion().equals( req.getRequestParameters().stream().filter( p -> p.getName().equals( "version" ) ).findFirst().get().getValue() ) ) {
            LOGGER.info( "Looks like we're using an outdated version. Updating our records." );
            jsonRequestFactory.setVersionForRequest( req, response.getVersion() );
            return doRequest( webClient, req, clazz, fnOnSuccess, fnOnError );
        }
        else if ( response == null || false == response.isSuccess() ) {
            if ( fnOnError != null ) {
                fnOnError.accept( response, redirectPage.getWebResponse().getContentAsString() );
            }
        }
        if ( fnOnSuccess != null ) {
            fnOnSuccess.accept( response, redirectPage.getWebResponse().getContentAsString() );
        }
        return response;
    }

    /**
     * Perform a web request and return the result as a JSON object. If the initial request resulted
     * in a failure due to an incorrect version, the version will be updated and retried.
     * 
     * @param webClient
     * @param req request to submit
     * @return raw response
     * @throws IOException
     */
    private JsonObject doRequest( WebClient webClient, WebRequest req ) throws IOException {
        getRateLimiter().acquire();
        Page redirectPage = webClient.getPage( req );
        LOGGER.debug( redirectPage.getWebResponse().getContentAsString() );

        JsonElement jelement = fromJson( redirectPage.getWebResponse().getContentAsString(), JsonElement.class );
        if ( null == jelement ) {
            throw new UnrecoverableFault( "Failed operation on: " + req.getUrl() + " with status code " + redirectPage.getWebResponse().getStatusCode() );
        }

        JsonObject jobject = jelement.getAsJsonObject();
        if ( null == jobject ) {
            throw new UnrecoverableFault( "Failed operation on: " + req.getUrl() + " with status code " + redirectPage.getWebResponse().getStatusCode() );
        }

        if ( jobject.get( "success" ) != null && false == jobject.get( "success" ).getAsBoolean() ) {
            String version = jobject.get( "version" ) == null ? null : jobject.get( "version" ).getAsString();
            if ( version == null ) {
                LOGGER.error( "Unexpected error." );
            }
            else if ( StringUtils.isNotBlank( version ) && false == jsonRequestFactory.getVersionForRequest( req ).equals( version ) ) {
                LOGGER.info( "Looks like we're using an outdated version. Updating our records." );
                jsonRequestFactory.setVersionForRequest( req, version );
                return doRequest( webClient, req );
            }
            LOGGER.error( redirectPage.getWebResponse().getContentAsString() );
            throw new UnrecoverableFault( "Failed operation on: " + req.getUrl() );
        }
        return jobject;
    }

}