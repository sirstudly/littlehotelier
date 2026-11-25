package com.macbackpackers.services;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

import com.macbackpackers.beans.AirbnbPayment;
import com.macbackpackers.services.AirbnbCsvParser.ParseResult;

public class AirbnbCsvParserTest {

    private static final String HEADER =
            "Date,Type,Confirmation Code,Booking date,Start date,End date,Guest,Amount,Service fee,Gross earnings\n";

    @Test
    public void parsesReservationOnly() throws Exception {
        String csv = HEADER
                + "11/06/2026,Reservation,HM9J4DACMM,11/03/2026,11/05/2026,11/06/2026,Anne Jarvis,19.43,3.57,23.00\n"
                + "11/06/2026,Payout,,,,,,,41.06,,\n";
        ParseResult result = AirbnbCsvParser.parse( csv );
        assertThat( result.getPayments(), hasSize( 1 ) );
        AirbnbPayment p = result.getPayments().get( 0 );
        assertThat( p.getConfirmationCode(), is( "HM9J4DACMM" ) );
        assertThat( p.getAmount(), comparesEqualTo( new BigDecimal( "19.43" ) ) );
        assertThat( p.getServiceFee(), comparesEqualTo( new BigDecimal( "3.57" ) ) );
        assertThat( p.getGrossEarnings(), comparesEqualTo( new BigDecimal( "23.00" ) ) );
        assertThat( p.getHasReservation(), is( "Y" ) );
        assertThat( AirbnbCsvParser.isAutoEligible( p ), is( true ) );
    }

    @Test
    public void consolidatesResolutionClawback() throws Exception {
        String csv = HEADER
                + "08/27/2026,Resolution Adjustment,HM5HZDPPWX,,07/29/2026,07/30/2026,Tyurker Okur,-27.88,,-27.88\n"
                + "08/01/2026,Reservation,HM5HZDPPWX,07/29/2026,07/29/2026,07/30/2026,Tyurker Okur,27.88,5.12,33.00\n";
        ParseResult result = AirbnbCsvParser.parse( csv );
        assertThat( result.getPayments(), hasSize( 1 ) );
        AirbnbPayment p = result.getPayments().get( 0 );
        assertThat( p.getNetAmount(), comparesEqualTo( BigDecimal.ZERO.setScale( 2 ) ) );
        assertThat( p.getHasResolutionAdjustment(), is( "Y" ) );
        assertThat( AirbnbCsvParser.isAutoEligible( p ), is( false ) );
        assertThat( AirbnbImportTransactionsJobKnownPattern.isKnown( p ), is( true ) );
    }

    @Test
    public void cancellationFeeOnlyNotAutoEligible() throws Exception {
        String csv = HEADER
                + "10/21/2026,Cancellation Fee,HMASJQ9ZJ2,,10/20/2026,10/21/2026,Vipin,-37.57,0.00,\n";
        ParseResult result = AirbnbCsvParser.parse( csv );
        AirbnbPayment p = result.getPayments().get( 0 );
        assertThat( p.getHasCancellationFee(), is( "Y" ) );
        assertThat( p.getHasReservation(), is( "N" ) );
        assertThat( AirbnbCsvParser.isAutoEligible( p ), is( false ) );
    }

    @Test
    public void pre2026StartDateIsBeforeScope() throws Exception {
        String csv = HEADER
                + "12/15/2025,Reservation,HMOLD2025,12/01/2025,12/14/2025,12/15/2025,Old Guest,10.00,1.50,11.50\n"
                + "01/02/2026,Reservation,HMNEW2026,01/01/2026,01/01/2026,01/02/2026,New Guest,20.00,3.00,23.00\n";
        ParseResult result = AirbnbCsvParser.parse( csv );
        assertThat( result.getPayments(), hasSize( 2 ) );
        AirbnbPayment oldRow = result.getPayments().stream()
                .filter( p -> "HMOLD2025".equals( p.getConfirmationCode() ) ).findFirst().orElse( null );
        AirbnbPayment newRow = result.getPayments().stream()
                .filter( p -> "HMNEW2026".equals( p.getConfirmationCode() ) ).findFirst().orElse( null );
        assertThat( oldRow, notNullValue() );
        assertThat( newRow, notNullValue() );
        assertThat( com.macbackpackers.jobs.AirbnbImportTransactionsJob.isBeforeScope( oldRow.getStartDate() ),
                is( true ) );
        assertThat( com.macbackpackers.jobs.AirbnbImportTransactionsJob.isBeforeScope( newRow.getStartDate() ),
                is( false ) );
    }

    private static final String HEADER_COMPLETED =
            "Date,Type,Confirmation Code,Booking date,Start date,End date,Guest,Amount,Service fee,Gross earnings,Paid out\n";

    private static String row( String... values ) {
        return String.join( ",", values ) + "\n";
    }

    private static String reservationRow( String date, String code, String amount ) {
        return row( date, "Reservation", code, "", "11/05/2026", "11/06/2026", "Guest " + code, amount, "0.00",
                amount, "" );
    }

    private static String payoutRow( String date, String paidOut ) {
        return row( date, "Payout", "", "", "", "", "", "", "", "", paidOut );
    }

    private static AirbnbPayment byCode( ParseResult result, String code ) {
        return result.getPayments().stream()
                .filter( p -> code.equals( p.getConfirmationCode() ) ).findFirst().orElse( null );
    }

    @Test
    public void completedExport_groupMatchesPayout_marksPaidOut() throws Exception {
        String csv = HEADER_COMPLETED
                + payoutRow( "11/06/2026", "50.00" )
                + reservationRow( "11/05/2026", "HMAAAA0001", "30.00" )
                + reservationRow( "11/04/2026", "HMBBBB0002", "20.00" )
                + payoutRow( "11/03/2026", "15.00" )
                + reservationRow( "11/03/2026", "HMCCCC0003", "15.00" );
        ParseResult result = AirbnbCsvParser.parse( csv );

        assertThat( result.getUnverifiedCodes(), empty() );
        assertThat( byCode( result, "HMAAAA0001" ).getPaidOutYn(), is( "Y" ) );
        assertThat( byCode( result, "HMBBBB0002" ).getPaidOutYn(), is( "Y" ) );
        assertThat( byCode( result, "HMCCCC0003" ).getPaidOutYn(), is( "Y" ) );
    }

    @Test
    public void completedExport_groupMismatch_isUnverifiedAndNotPaid() throws Exception {
        String csv = HEADER_COMPLETED
                + payoutRow( "11/06/2026", "50.00" )
                + reservationRow( "11/05/2026", "HMAAAA0001", "30.00" )
                + reservationRow( "11/04/2026", "HMBBBB0002", "19.00" );
        ParseResult result = AirbnbCsvParser.parse( csv );

        assertThat( result.getUnverifiedCodes(), containsInAnyOrder( "HMAAAA0001", "HMBBBB0002" ) );
        AirbnbPayment a = byCode( result, "HMAAAA0001" );
        assertThat( a.getPaidOutYn(), is( "N" ) );
        assertThat( a.getProcessingStatus(), is( AirbnbPayment.STATUS_NEEDS_REVIEW ) );
        assertThat( a.getStatusReason(), containsString( "Airbnb payout group not verified" ) );
    }

    @Test
    public void completedExport_rowsAboveFirstPayout_areNotPaidOut() throws Exception {
        String csv = HEADER_COMPLETED
                + reservationRow( "11/07/2026", "HMTOP00001", "25.00" )
                + payoutRow( "11/06/2026", "10.00" )
                + reservationRow( "11/05/2026", "HMBELOW001", "10.00" );
        ParseResult result = AirbnbCsvParser.parse( csv );

        assertThat( result.getUnverifiedCodes(), empty() );
        assertThat( byCode( result, "HMTOP00001" ).getPaidOutYn(), is( "N" ) );
        assertThat( byCode( result, "HMBELOW001" ).getPaidOutYn(), is( "Y" ) );
    }

    @Test
    public void completedExport_dateIncreaseInGroup_isUnverified() throws Exception {
        String csv = HEADER_COMPLETED
                + payoutRow( "11/06/2026", "50.00" )
                + reservationRow( "11/05/2026", "HMAAAA0001", "30.00" )
                + reservationRow( "11/07/2026", "HMBBBB0002", "20.00" );
        ParseResult result = AirbnbCsvParser.parse( csv );

        assertThat( result.getUnverifiedCodes(), containsInAnyOrder( "HMAAAA0001", "HMBBBB0002" ) );
        assertThat( byCode( result, "HMBBBB0002" ).getPaidOutYn(), is( "N" ) );
    }

    @Test
    public void pendingExport_noPaidOutColumn_allUnpaid() throws Exception {
        String csv = HEADER
                + "11/05/2026,Reservation,HMPEND0001,11/03/2026,11/05/2026,11/06/2026,Guest,19.43,3.57,23.00\n";
        ParseResult result = AirbnbCsvParser.parse( csv );

        assertThat( result.getUnverifiedCodes(), empty() );
        assertThat( byCode( result, "HMPEND0001" ).getPaidOutYn(), is( "N" ) );
    }

    /** Access package-visible helper without coupling test to job class load quirks. */
    static final class AirbnbImportTransactionsJobKnownPattern {
        static boolean isKnown( AirbnbPayment p ) {
            return com.macbackpackers.jobs.AirbnbImportTransactionsJob.isKnownPattern( p );
        }
    }
}
