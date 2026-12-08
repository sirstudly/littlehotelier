package com.macbackpackers.scrapers;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.macbackpackers.beans.CardDetails;
import com.macbackpackers.beans.bdc.BookingComRefundRequest;
import com.macbackpackers.beans.bdc.BookingComVCCToCharge;
import com.macbackpackers.exceptions.MissingUserDataException;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * HTTP client for the standalone {@code bookingcomscraper} service.
 * When {@code bdc.scraper.url} is blank, {@link #isEnabled()} is false and callers
 * should fall back to {@link BookingComSeleniumScraper}.
 */
@Component
public class BookingComScraperClient {

    private final Logger LOGGER = LoggerFactory.getLogger( getClass() );

    @Value( "${bdc.scraper.url:}" )
    private String baseUrl;

    @Value( "${bdc.scraper.token:}" )
    private String token;

    @Value( "${bdc.scraper.timeout.seconds:180}" )
    private int timeoutSeconds;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout( Duration.ofSeconds( 15 ) )
            .build();

    private final Gson gson = new Gson();

    public boolean isEnabled() {
        return StringUtils.isNotBlank( baseUrl );
    }

    public void verifyLogin() throws IOException {
        request( "POST", "/bdc/v1/session/verify", null );
    }

    public void lookupReservation( String hotelId, String reservationId ) throws IOException {
        request( "GET",
                "/bdc/v1/hotels/" + enc( hotelId ) + "/reservations/" + enc( reservationId ),
                null );
    }

    public BigDecimal getVirtualCardBalance( String hotelId, String reservationId ) throws IOException {
        String body = request( "GET",
                "/bdc/v1/hotels/" + enc( hotelId ) + "/reservations/" + enc( reservationId ) + "/vcc-balance",
                null );
        JsonObject root = JsonParser.parseString( body ).getAsJsonObject();
        if ( root.get( "balance" ) == null ) {
            throw new IOException( "Missing balance in response: " + body );
        }
        return new BigDecimal( root.get( "balance" ).getAsString() );
    }

    public CardDetails returnCardDetailsForBooking( String hotelId, String reservationId )
            throws IOException {
        String body = request( "GET",
                "/bdc/v1/hotels/" + enc( hotelId ) + "/reservations/" + enc( reservationId ) + "/card-details",
                null );
        JsonObject root = JsonParser.parseString( body ).getAsJsonObject();
        CardDetails card = new CardDetails();
        card.setName( textOrEmpty( root, "name" ) );
        card.setCardNumber( textOrEmpty( root, "cardNumber" ) );
        card.setCardType( textOrEmpty( root, "cardType" ) );
        card.setExpiry( textOrEmpty( root, "expiry" ) );
        card.setCvv( StringUtils.trimToNull( textOrEmpty( root, "cvv" ) ) );
        if ( StringUtils.isBlank( card.getCardNumber() ) ) {
            throw new MissingUserDataException( "Card number missing from remote card-details response." );
        }
        return card;
    }

    public boolean markCreditCardAsInvalid( String hotelId, String reservationId, String last4Digits )
            throws IOException {
        JsonObject payload = new JsonObject();
        payload.addProperty( "last4Digits", last4Digits );
        String body = request( "POST",
                "/bdc/v1/hotels/" + enc( hotelId ) + "/reservations/" + enc( reservationId ) + "/mark-card-invalid",
                gson.toJson( payload ) );
        JsonObject root = JsonParser.parseString( body ).getAsJsonObject();
        return root.has( "marked" ) && root.get( "marked" ).getAsBoolean();
    }

    public List<BookingComVCCToCharge> getAllVCCBookingsThatCanBeCharged( String hotelId )
            throws IOException {
        String body = request( "GET",
                "/bdc/v1/hotels/" + enc( hotelId ) + "/vccs/chargeable",
                null );
        JsonObject root = JsonParser.parseString( body ).getAsJsonObject();
        JsonArray items = root.getAsJsonArray( "items" );
        List<BookingComVCCToCharge> out = new ArrayList<>();
        if ( items == null ) {
            return out;
        }
        for ( JsonElement el : items ) {
            JsonObject o = el.getAsJsonObject();
            out.add( new BookingComVCCToCharge(
                    o.get( "bookingRef" ).getAsString(),
                    LocalDate.parse( o.get( "chargeBeforeDate" ).getAsString() ),
                    new BigDecimal( o.get( "amount" ).getAsString() ) ) );
        }
        return out;
    }

    public List<BookingComRefundRequest> getAllVCCBookingsThatMustBeRefunded( String hotelId )
            throws IOException {
        String body = request( "GET",
                "/bdc/v1/hotels/" + enc( hotelId ) + "/vccs/refundable",
                null );
        JsonObject root = JsonParser.parseString( body ).getAsJsonObject();
        JsonArray items = root.getAsJsonArray( "items" );
        List<BookingComRefundRequest> out = new ArrayList<>();
        if ( items == null ) {
            return out;
        }
        for ( JsonElement el : items ) {
            JsonObject o = el.getAsJsonObject();
            out.add( new BookingComRefundRequest(
                    o.get( "bookingRef" ).getAsString(),
                    o.get( "reason" ).getAsString(),
                    new BigDecimal( o.get( "refundAmount" ).getAsString() ) ) );
        }
        return out;
    }

    private String request( String method, String path, String jsonBody ) throws IOException {
        String root = StringUtils.removeEnd( baseUrl.trim(), "/" );
        URI uri = URI.create( root + path );
        HttpRequest.Builder builder = HttpRequest.newBuilder( uri )
                .timeout( Duration.ofSeconds( timeoutSeconds ) )
                .header( "Accept", "application/json" );
        if ( StringUtils.isNotBlank( token ) ) {
            builder.header( "X-Bdc-Token", token );
        }
        if ( "POST".equals( method ) ) {
            String body = jsonBody == null ? "{}" : jsonBody;
            builder.header( "Content-Type", "application/json" );
            builder.POST( HttpRequest.BodyPublishers.ofString( body ) );
        }
        else {
            builder.GET();
        }

        LOGGER.info( "BDC scraper {} {}", method, path );
        HttpResponse<String> response;
        try {
            response = httpClient.send( builder.build(), HttpResponse.BodyHandlers.ofString() );
        }
        catch ( InterruptedException e ) {
            Thread.currentThread().interrupt();
            throw new IOException( "Interrupted calling bdc-scraper " + path, e );
        }

        int status = response.statusCode();
        String body = response.body() == null ? "" : response.body();
        if ( status >= 200 && status < 300 ) {
            return body;
        }
        throwMappedError( status, body, path );
        return body; // unreachable
    }

    /**
     * Package-visible for unit tests.
     */
    void throwMappedError( int status, String body, String path ) throws IOException {
        String code = null;
        String message = body;
        try {
            JsonObject err = JsonParser.parseString( body ).getAsJsonObject();
            if ( err.has( "error" ) ) {
                code = err.get( "error" ).getAsString();
            }
            if ( err.has( "message" ) ) {
                message = err.get( "message" ).getAsString();
            }
        }
        catch ( Exception ignored ) {
            // keep raw body
        }

        if ( "CARD_UNAVAILABLE".equals( code ) || "ACCESS_DENIED".equals( code ) || status == 404 || status == 403 ) {
            throw new MissingUserDataException(
                    "bdc-scraper " + path + " (" + status + " " + code + "): " + message );
        }
        if ( status == 428 || status == 502 || status == 503 ) {
            throw new IOException(
                    "bdc-scraper challenge/upstream " + path + " (" + status + " " + code + "): " + message );
        }
        if ( status == 401 ) {
            throw new IOException( "bdc-scraper unauthorized: check bdc.scraper.token" );
        }
        throw new IOException( "bdc-scraper " + path + " failed HTTP " + status + ": " + message );
    }

    private static String enc( String value ) {
        return java.net.URLEncoder.encode( value, java.nio.charset.StandardCharsets.UTF_8 );
    }

    private static String textOrEmpty( JsonObject root, String field ) {
        if ( root.get( field ) == null || root.get( field ).isJsonNull() ) {
            return "";
        }
        return root.get( field ).getAsString();
    }
}
