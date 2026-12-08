package com.macbackpackers.scrapers;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.macbackpackers.beans.CardDetails;
import com.macbackpackers.beans.bdc.BookingComRefundRequest;
import com.macbackpackers.beans.bdc.BookingComVCCToCharge;
import com.macbackpackers.exceptions.MissingUserDataException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

public class BookingComScraperClientTest {

    private HttpServer server;
    private BookingComScraperClient client;
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastToken = new AtomicReference<>();

    @BeforeEach
    public void setUp() throws Exception {
        server = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
        server.setExecutor( Executors.newCachedThreadPool() );
        server.createContext( "/", this::handle );
        server.start();

        client = new BookingComScraperClient();
        ReflectionTestUtils.setField( client, "baseUrl",
                "http://127.0.0.1:" + server.getAddress().getPort() );
        ReflectionTestUtils.setField( client, "token", "test-token" );
        ReflectionTestUtils.setField( client, "timeoutSeconds", 30 );
    }

    @AfterEach
    public void tearDown() {
        if ( server != null ) {
            server.stop( 0 );
        }
    }

    private String responseBody = "{}";
    private int responseStatus = 200;

    private void handle( HttpExchange exchange ) throws IOException {
        lastPath.set( exchange.getRequestURI().getPath() );
        lastToken.set( exchange.getRequestHeaders().getFirst( "X-Bdc-Token" ) );
        byte[] bytes = responseBody.getBytes( StandardCharsets.UTF_8 );
        exchange.getResponseHeaders().add( "Content-Type", "application/json" );
        exchange.sendResponseHeaders( responseStatus, bytes.length );
        try ( OutputStream os = exchange.getResponseBody() ) {
            os.write( bytes );
        }
    }

    @Test
    public void isEnabledWhenUrlSet() {
        assertThat( client.isEnabled(), is( true ) );
        ReflectionTestUtils.setField( client, "baseUrl", "" );
        assertThat( client.isEnabled(), is( false ) );
    }

    @Test
    public void verifyLoginPostsWithToken() throws Exception {
        responseBody = "{\"ok\":true,\"url\":\"https://admin.booking.com/...\"}";
        client.verifyLogin();
        assertThat( lastPath.get(), is( "/bdc/v1/session/verify" ) );
        assertThat( lastToken.get(), is( "test-token" ) );
    }

    @Test
    public void getVirtualCardBalanceParsesBalance() throws Exception {
        responseBody = "{\"balance\":\"42.50\"}";
        BigDecimal bal = client.getVirtualCardBalance( "123", "999" );
        assertThat( bal.compareTo( new BigDecimal( "42.50" ) ), is( 0 ) );
        assertThat( lastPath.get(), is( "/bdc/v1/hotels/123/reservations/999/vcc-balance" ) );
    }

    @Test
    public void returnCardDetailsMapsFields() throws Exception {
        responseBody = "{"
                + "\"name\":\"Guest Name\","
                + "\"cardNumber\":\"4111111111111111\","
                + "\"cardType\":\"Visa\","
                + "\"expiry\":\"0327\","
                + "\"cvv\":\"123\""
                + "}";
        CardDetails card = client.returnCardDetailsForBooking( "1", "2" );
        assertThat( card.getName(), is( "Guest Name" ) );
        assertThat( card.getCardNumber(), is( "4111111111111111" ) );
        assertThat( card.getExpiry(), is( "0327" ) );
        assertThat( card.getCvv(), is( "123" ) );
    }

    @Test
    public void chargeableListMapsItems() throws Exception {
        responseBody = "{\"items\":[{"
                + "\"bookingRef\":\"111\","
                + "\"chargeBeforeDate\":\"2026-05-01\","
                + "\"amount\":\"45.00\""
                + "}]}";
        List<BookingComVCCToCharge> items = client.getAllVCCBookingsThatCanBeCharged( "9" );
        assertThat( items.size(), is( 1 ) );
        assertThat( items.get( 0 ).getBookingRef(), is( "111" ) );
        assertThat( items.get( 0 ).getChargeBeforeDate(), is( LocalDate.parse( "2026-05-01" ) ) );
        assertThat( items.get( 0 ).getAmount().compareTo( new BigDecimal( "45.00" ) ), is( 0 ) );
    }

    @Test
    public void refundableListMapsItems() throws Exception {
        responseBody = "{\"items\":[{"
                + "\"bookingRef\":\"222\","
                + "\"reason\":\"Force majeure\","
                + "\"refundAmount\":\"10.00\""
                + "}]}";
        List<BookingComRefundRequest> items = client.getAllVCCBookingsThatMustBeRefunded( "9" );
        assertThat( items.size(), is( 1 ) );
        assertThat( items.get( 0 ).getReason(), is( "Force majeure" ) );
    }

    @Test
    public void markInvalidPostsLast4() throws Exception {
        responseBody = "{\"marked\":true}";
        assertTrue( client.markCreditCardAsInvalid( "1", "2", "1234" ) );
        assertThat( lastPath.get(),
                is( "/bdc/v1/hotels/1/reservations/2/mark-card-invalid" ) );
    }

    @Test
    public void cardUnavailableMapsToMissingUserData() {
        responseStatus = 404;
        responseBody = "{\"error\":\"CARD_UNAVAILABLE\",\"message\":\"gone\"}";
        assertThrows( MissingUserDataException.class,
                () -> client.returnCardDetailsForBooking( "1", "2" ) );
    }

    @Test
    public void challengeMapsToIoException() {
        responseStatus = 428;
        responseBody = "{\"error\":\"CHALLENGE_REQUIRED\",\"message\":\"waf\"}";
        assertThrows( IOException.class,
                () -> client.verifyLogin() );
    }
}
