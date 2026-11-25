package com.macbackpackers.services;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.htmlunit.WebClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

import com.macbackpackers.beans.AirbnbPayment;
import com.macbackpackers.beans.cloudbeds.responses.Customer;
import com.macbackpackers.beans.cloudbeds.responses.Reservation;
import com.macbackpackers.beans.cloudbeds.responses.TransactionRecord;
import com.macbackpackers.dao.WordPressDAO;
import com.macbackpackers.jobs.AirbnbImportTransactionsJob;
import com.macbackpackers.scrapers.CloudbedsScraper;

public class AirbnbPaymentReconcileServiceTest {

    @Test
    public void netAirbnbPrepaid_sumsCreditsAndRefunds() {
        TransactionRecord credit = payment( "airbnb", "27.88", CloudbedsScraper.AIRBNB_PREPAID_PAYMENT_DESCRIPTION );
        TransactionRecord refund = payment( "airbnb", "-27.88",
                CloudbedsScraper.AIRBNB_RESOLUTION_REFUND_DESCRIPTION );
        BigDecimal net = AirbnbPaymentReconcileService.netAirbnbPrepaid( Arrays.asList( credit, refund ) );
        assertThat( net, comparesEqualTo( BigDecimal.ZERO.setScale( 2 ) ) );
    }

    @Test
    public void unsafeCredits_ignoreOnsiteTerminalAndAirbnb() {
        TransactionRecord airbnb = payment( "airbnb", "19.43", CloudbedsScraper.AIRBNB_PREPAID_PAYMENT_DESCRIPTION );
        TransactionRecord terminal = payment( "OnsiteTerminal", "5.00", "Onsite Terminal" );
        TransactionRecord card = payment( "cards", "10.00", "Visa" );
        List<TransactionRecord> unsafe = AirbnbPaymentReconcileService.unsafeNonAirbnbPaymentCredits(
                Arrays.asList( airbnb, terminal, card ) );
        assertThat( unsafe, hasSize( 1 ) );
        assertThat( unsafe.get( 0 ).getPaymentType(), is( "cards" ) );
    }

    @Test
    public void hasResolutionRefund_matchesClawbackNote() {
        TransactionRecord refund = payment( "airbnb", "-27.88",
                CloudbedsScraper.AIRBNB_RESOLUTION_REFUND_DESCRIPTION );
        assertThat( AirbnbPaymentReconcileService.hasResolutionRefund(
                Collections.singletonList( refund ), new BigDecimal( "27.88" ) ), is( true ) );
        assertThat( AirbnbPaymentReconcileService.hasResolutionRefund(
                Collections.singletonList( refund ), new BigDecimal( "10.00" ) ), is( false ) );
    }

    @Test
    public void resolveRoomRatePlusVat_usesFolioWhenPresent() {
        TransactionRecord rate = folioLine( "rate", "Room rate", "23.33" );
        TransactionRecord vat = folioLine( "tax", "VAT", "4.67" );
        Reservation res = new Reservation();
        res.setChannelPriceListed( new BigDecimal( "999.00" ) );
        BigDecimal total = AirbnbPaymentReconcileService.resolveRoomRatePlusVat(
                Arrays.asList( rate, vat ), res );
        assertThat( total, comparesEqualTo( new BigDecimal( "28.00" ) ) );
    }

    @Test
    public void resolveRoomRatePlusVat_fallsBackToChannelPriceWhenFolioEmptyOnLiveBooking() {
        Reservation res = new Reservation();
        res.setReservationId( "190181178" );
        res.setStatus( "confirmed" );
        res.setChannelPriceListed( new BigDecimal( "281.00" ) );
        BigDecimal total = AirbnbPaymentReconcileService.resolveRoomRatePlusVat(
                Collections.emptyList(), res );
        assertThat( total, comparesEqualTo( new BigDecimal( "281.00" ) ) );
    }

    @Test
    public void resolveRoomRatePlusVat_doesNotFallBackWhenCanceledOrNoShow() {
        Reservation canceled = new Reservation();
        canceled.setStatus( "canceled" );
        canceled.setChannelPriceListed( new BigDecimal( "187.00" ) );
        assertThat( AirbnbPaymentReconcileService.resolveRoomRatePlusVat(
                Collections.emptyList(), canceled ),
                comparesEqualTo( BigDecimal.ZERO.setScale( 2 ) ) );

        Reservation noShow = new Reservation();
        noShow.setStatus( "no_show" );
        noShow.setChannelPriceListed( new BigDecimal( "23.00" ) );
        assertThat( AirbnbPaymentReconcileService.resolveRoomRatePlusVat(
                Collections.emptyList(), noShow ),
                comparesEqualTo( BigDecimal.ZERO.setScale( 2 ) ) );
    }

    @Test
    public void isLiveBookingForRoomRateFallback_onlyConfirmedCheckedInCheckedOut() {
        assertThat( AirbnbPaymentReconcileService.isLiveBookingForRoomRateFallback(
                reservationWithStatus( "confirmed" ) ), is( true ) );
        assertThat( AirbnbPaymentReconcileService.isLiveBookingForRoomRateFallback(
                reservationWithStatus( "checked_in" ) ), is( true ) );
        assertThat( AirbnbPaymentReconcileService.isLiveBookingForRoomRateFallback(
                reservationWithStatus( "checked_out" ) ), is( true ) );
        assertThat( AirbnbPaymentReconcileService.isLiveBookingForRoomRateFallback(
                reservationWithStatus( "canceled" ) ), is( false ) );
        assertThat( AirbnbPaymentReconcileService.isLiveBookingForRoomRateFallback(
                reservationWithStatus( "no_show" ) ), is( false ) );
    }

    @Test
    public void hasServiceFeeAdjust_matchesRonbotNote() {
        TransactionRecord adjust = folioLine( "adjustment", "Room Revenue - Manual", "-8.68" );
        adjust.setNotes( CloudbedsScraper.AIRBNB_SERVICE_FEE_ADJUST_NOTE );
        assertThat( AirbnbPaymentReconcileService.hasServiceFeeAdjust(
                Collections.singletonList( adjust ) ), is( true ) );
        assertThat( AirbnbPaymentReconcileService.hasServiceFeeAdjust(
                Collections.emptyList() ), is( false ) );
    }

    @Test
    public void sumFolioRoomRatePlusVat_ignoresServiceFeeAdjust() {
        TransactionRecord rate = folioLine( "rate", "Room rate", "20.00" );
        TransactionRecord adjust = folioLine( "adjustment", "Room Revenue - Manual", "-3.57" );
        adjust.setNotes( CloudbedsScraper.AIRBNB_SERVICE_FEE_ADJUST_NOTE );
        assertThat( AirbnbPaymentReconcileService.sumFolioRoomRatePlusVat(
                Arrays.asList( rate, adjust ) ),
                comparesEqualTo( new BigDecimal( "20.00" ) ) );
        assertThat( AirbnbPaymentReconcileService.sumFolioRoomRatePlusVat( Collections.emptyList() ),
                comparesEqualTo( BigDecimal.ZERO.setScale( 2 ) ) );
    }

    @Test
    public void resolveRoomRatePlusVat_staysZeroWithoutFolioOrChannel() {
        Reservation res = new Reservation();
        res.setStatus( "confirmed" );
        BigDecimal total = AirbnbPaymentReconcileService.resolveRoomRatePlusVat(
                Collections.emptyList(), res );
        assertThat( total, comparesEqualTo( BigDecimal.ZERO.setScale( 2 ) ) );
    }

    @Test
    public void knownPatterns_coverHsh2026Cases() {
        AirbnbPayment reservationOnly = new AirbnbPayment();
        reservationOnly.setHasReservation( "Y" );
        reservationOnly.setAmount( new BigDecimal( "19.43" ) );
        reservationOnly.setGrossEarnings( new BigDecimal( "23.00" ) );
        reservationOnly.setNetAmount( new BigDecimal( "19.43" ) );
        reservationOnly.setPostPaymentField( AirbnbPayment.FIELD_AMOUNT );
        assertThat( AirbnbImportTransactionsJob.isKnownPattern( reservationOnly ), is( true ) );

        AirbnbPayment resolution = new AirbnbPayment();
        resolution.setHasReservation( "Y" );
        resolution.setHasResolutionAdjustment( "Y" );
        resolution.setNetAmount( BigDecimal.ZERO.setScale( 2 ) );
        assertThat( AirbnbImportTransactionsJob.isKnownPattern( resolution ), is( true ) );

        AirbnbPayment cancellation = new AirbnbPayment();
        cancellation.setHasCancellationFee( "Y" );
        cancellation.setAmount( new BigDecimal( "-37.57" ) );
        assertThat( AirbnbImportTransactionsJob.isKnownPattern( cancellation ), is( true ) );
    }

    private static final String CODE = "HMRECON001";
    private static final String RES_ID = "123456";

    private CloudbedsScraper scraper;
    private WordPressDAO dao;
    private WebClient webClient;
    private AirbnbPaymentReconcileService service;

    @BeforeEach
    public void setUpService() throws Exception {
        scraper = mock( CloudbedsScraper.class );
        dao = mock( WordPressDAO.class );
        webClient = mock( WebClient.class );
        service = new AirbnbPaymentReconcileService();
        setField( service, "cloudbedsScraper", scraper );
        setField( service, "dao", dao );
    }

    @Test
    public void cancelled_unpaid_voidsPrepaid_processed() throws Exception {
        stubBooking( "canceled", "0.00", airbnbPrepaidLine( "19.43" ) );
        AirbnbPayment p = importRow( "N", "Y" );

        AirbnbPaymentReconcileService.ReconcileResult result =
                service.reconcile( webClient, p, AirbnbPaymentReconcileService.ACTION_AUTO );

        assertThat( result.getStatus(), is( AirbnbPayment.STATUS_PROCESSED ) );
        verify( scraper ).voidFolioPayment( webClient, RES_ID, "PAY-AIRBNB" );
    }

    @Test
    public void cancelled_paidOut_needsReview_noVoid() throws Exception {
        stubBooking( "canceled", "0.00", airbnbPrepaidLine( "19.43" ) );
        AirbnbPayment p = importRow( "Y", "Y" );

        AirbnbPaymentReconcileService.ReconcileResult result =
                service.reconcile( webClient, p, AirbnbPaymentReconcileService.ACTION_AUTO );

        assertThat( result.getStatus(), is( AirbnbPayment.STATUS_NEEDS_REVIEW ) );
        verify( scraper, never() ).voidFolioPayment( ArgumentMatchers.any(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString() );
    }

    @Test
    public void cancelled_unpaid_nonAirbnbCredit_needsReview_noVoid() throws Exception {
        stubBooking( "canceled", "0.00", airbnbPrepaidLine( "19.43" ),
                payment( "Cash", "50.00", "Front desk cash" ) );
        AirbnbPayment p = importRow( "N", "Y" );

        AirbnbPaymentReconcileService.ReconcileResult result =
                service.reconcile( webClient, p, AirbnbPaymentReconcileService.ACTION_AUTO );

        assertThat( result.getStatus(), is( AirbnbPayment.STATUS_NEEDS_REVIEW ) );
        verify( scraper, never() ).voidFolioPayment( ArgumentMatchers.any(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString() );
    }

    @Test
    public void cancelled_unpaid_balanceRemains_needsReview() throws Exception {
        stubBooking( "canceled", "40.00", airbnbPrepaidLine( "19.43" ) );
        AirbnbPayment p = importRow( "N", "Y" );

        AirbnbPaymentReconcileService.ReconcileResult result =
                service.reconcile( webClient, p, AirbnbPaymentReconcileService.ACTION_AUTO );

        assertThat( result.getStatus(), is( AirbnbPayment.STATUS_NEEDS_REVIEW ) );
        verify( scraper ).voidFolioPayment( webClient, RES_ID, "PAY-AIRBNB" );
    }

    @Test
    public void cancelEmail_unpaid_voidsPrepaid_processed() throws Exception {
        stubBooking( "canceled", "0.00", airbnbPrepaidLine( "19.43" ) );
        AirbnbPayment p = importRow( "N", "Y" );

        AirbnbPaymentReconcileService.ReconcileResult result = service.reconcile( webClient, p,
                AirbnbPaymentReconcileService.ACTION_VOID_UNPAID_ON_CANCEL );

        assertThat( result.getStatus(), is( AirbnbPayment.STATUS_PROCESSED ) );
        verify( scraper ).voidFolioPayment( webClient, RES_ID, "PAY-AIRBNB" );
    }

    @Test
    public void cancelEmail_paidOut_needsReview_noVoid() throws Exception {
        stubBooking( "canceled", "0.00", airbnbPrepaidLine( "19.43" ) );
        AirbnbPayment p = importRow( "Y", "Y" );

        AirbnbPaymentReconcileService.ReconcileResult result = service.reconcile( webClient, p,
                AirbnbPaymentReconcileService.ACTION_VOID_UNPAID_ON_CANCEL );

        assertThat( result.getStatus(), is( AirbnbPayment.STATUS_NEEDS_REVIEW ) );
        verify( scraper, never() ).voidFolioPayment( ArgumentMatchers.any(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString() );
    }

    @Test
    public void cancelEmail_bookingNotCanceled_needsReview_noVoid() throws Exception {
        stubBooking( "confirmed", "0.00", airbnbPrepaidLine( "19.43" ) );
        AirbnbPayment p = importRow( "N", "Y" );

        AirbnbPaymentReconcileService.ReconcileResult result = service.reconcile( webClient, p,
                AirbnbPaymentReconcileService.ACTION_VOID_UNPAID_ON_CANCEL );

        assertThat( result.getStatus(), is( AirbnbPayment.STATUS_NEEDS_REVIEW ) );
        verify( scraper, never() ).voidFolioPayment( ArgumentMatchers.any(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString() );
    }

    /** Cloudbeds match: one Airbnb channel-collect reservation with the given status, folio and balance. */
    private void stubBooking( String status, String balanceDue, TransactionRecord... folio ) throws Exception {
        Customer match = new Customer();
        match.setId( RES_ID );
        match.setThirdPartyIdentifier( CODE );
        when( scraper.getReservations( webClient, CODE ) ).thenReturn( Collections.singletonList( match ) );

        Reservation res = new Reservation();
        res.setReservationId( RES_ID );
        res.setStatus( status );
        res.setSourceName( "Airbnb (API)" );
        res.setThirdPartyIdentifier( CODE );
        res.setBalanceDue( new BigDecimal( balanceDue ) );
        when( scraper.getReservationRetry( webClient, RES_ID ) ).thenReturn( res );
        when( scraper.getTransactionsByReservation( webClient, RES_ID ) ).thenReturn( Arrays.asList( folio ) );
    }

    private static TransactionRecord airbnbPrepaidLine( String paid ) {
        TransactionRecord t = payment( "airbnb", paid, CloudbedsScraper.AIRBNB_PREPAID_PAYMENT_DESCRIPTION );
        t.setPaymentId( "PAY-AIRBNB" );
        t.setCanBeVoided( true );
        t.setVoidFlag( false );
        return t;
    }

    private static AirbnbPayment importRow( String paidOutYn, String hasReservationYn ) {
        AirbnbPayment p = new AirbnbPayment();
        p.setConfirmationCode( CODE );
        p.setHasReservation( hasReservationYn );
        p.setPaidOutYn( paidOutYn );
        p.setAmount( new BigDecimal( "19.43" ) );
        p.setPostPaymentField( AirbnbPayment.FIELD_AMOUNT );
        return p;
    }

    private static void setField( Object target, String name, Object value ) throws Exception {
        Field f = target.getClass().getDeclaredField( name );
        f.setAccessible( true );
        f.set( target, value );
    }

    private static Reservation reservationWithStatus( String status ) {
        Reservation res = new Reservation();
        res.setStatus( status );
        return res;
    }

    private static TransactionRecord payment( String paymentType, String paid, String notes ) {
        TransactionRecord t = new TransactionRecord();
        t.setType( "payment" );
        t.setPaymentType( paymentType );
        t.setPaid( paid );
        t.setNotes( notes );
        t.setDescription( notes );
        return t;
    }

    private static TransactionRecord folioLine( String type, String description, String credit ) {
        TransactionRecord t = new TransactionRecord();
        t.setType( type );
        t.setDescription( description );
        t.setCredit( credit );
        return t;
    }
}
