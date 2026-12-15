package com.macbackpackers.scrapers.cloudbedsws;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;

import org.htmlunit.WebClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationContext;

import com.macbackpackers.beans.cloudbeds.responses.Reservation;
import com.macbackpackers.dao.WordPressDAO;
import com.macbackpackers.jobs.CreatePrepaidChargeJob;
import com.macbackpackers.jobs.PrepaidChargeJob;
import com.macbackpackers.scrapers.CloudbedsScraper;

public class BookingComPrepaidChargeEventListenerTest {

    private static final String PROPERTY_ID = "17363";
    private static final String SOURCE_ID = "75120";

    private WordPressDAO dao;
    private CloudbedsScraper scraper;
    private CloudbedsCalendarEventRegistry registry;
    private ApplicationContext appContext;
    private WebClient webClient;
    private BookingComPrepaidChargeEventListener listener;

    @BeforeEach
    public void setUp() throws Exception {
        dao = mock( WordPressDAO.class );
        scraper = mock( CloudbedsScraper.class );
        registry = new CloudbedsCalendarEventRegistry();
        appContext = mock( ApplicationContext.class );
        webClient = mock( WebClient.class );

        listener = new BookingComPrepaidChargeEventListener();
        setField( listener, "dao", dao );
        setField( listener, "cloudbedsScraper", scraper );
        setField( listener, "eventRegistry", registry );
        setField( listener, "context", appContext );

        when( appContext.getBean( eq( "webClientForCloudbeds" ), eq( WebClient.class ) ) )
                .thenReturn( webClient );
        when( scraper.lookupBookingComPrepaidSubSourceIds( webClient ) )
                .thenReturn( Collections.singleton( SOURCE_ID ) );
        when( dao.hasPrepaidChargeJobForReservation( anyString() ) ).thenReturn( false );
        when( dao.hasPendingCreatePrepaidChargeJob() ).thenReturn( false );
    }

    @Test
    public void onUpdate_enqueuesWhenVccChargeableToday() throws Exception {
        when( scraper.getReservation( webClient, "190514833" ) )
                .thenReturn( chargeableReservation( "190514833", LocalDate.now().minusDays( 1 ) ) );

        CloudbedsCalendarEvent assigned = bdcEvent( "evt-1", "190514833", "112559-1" );
        CloudbedsCalendarUpdate update = new CloudbedsCalendarUpdate();
        update.setPayloadAction( "changes" );
        update.setEvents( Collections.singletonList( assigned ) );

        listener.onUpdate( PROPERTY_ID, update );

        ArgumentCaptor<PrepaidChargeJob> captor = ArgumentCaptor.forClass( PrepaidChargeJob.class );
        verify( dao, times( 1 ) ).insertJob( captor.capture() );
        assertEquals( "190514833", captor.getValue().getReservationId() );
    }

    @Test
    public void onUpdate_skipsWhenChargeAsOfInFuture() throws Exception {
        when( scraper.getReservation( webClient, "190514833" ) )
                .thenReturn( chargeableReservation( "190514833", LocalDate.now().plusDays( 3 ) ) );

        CloudbedsCalendarEvent assigned = bdcEvent( "evt-1", "190514833", "112559-1" );
        CloudbedsCalendarUpdate update = new CloudbedsCalendarUpdate();
        update.setPayloadAction( "changes" );
        update.setEvents( Collections.singletonList( assigned ) );

        listener.onUpdate( PROPERTY_ID, update );

        verify( dao, never() ).insertJob( any() );
    }

    @Test
    public void onUpdate_skipsWhenCooldownHit() throws Exception {
        when( dao.hasPrepaidChargeJobForReservation( "190514833" ) ).thenReturn( true );

        CloudbedsCalendarEvent assigned = bdcEvent( "evt-1", "190514833", "112559-1" );
        CloudbedsCalendarUpdate update = new CloudbedsCalendarUpdate();
        update.setPayloadAction( "changes" );
        update.setEvents( Collections.singletonList( assigned ) );

        listener.onUpdate( PROPERTY_ID, update );

        verify( dao, never() ).insertJob( any() );
        verify( scraper, never() ).getReservation( any(), anyString() );
    }

    @Test
    public void onUpdate_skipsHotelCollectCalendarEvent() throws Exception {
        CloudbedsCalendarEvent hotelCollect = bdcEvent( "evt-1", "190514833", "112559-1" );
        Map<String, String> raw = new LinkedHashMap<>( hotelCollect.getRaw() );
        raw.put( "is_hotel_collect_payment", "1" );
        hotelCollect = new CloudbedsCalendarEvent( raw );

        CloudbedsCalendarUpdate update = new CloudbedsCalendarUpdate();
        update.setPayloadAction( "changes" );
        update.setEvents( Collections.singletonList( hotelCollect ) );

        listener.onUpdate( PROPERTY_ID, update );

        verify( dao, never() ).insertJob( any() );
        verify( scraper, never() ).getReservation( any(), anyString() );
    }

    @Test
    public void onUpdate_orphanNonAssignedDelete_schedulesDebouncedCreate() {
        CloudbedsCalendarUpdate update = orphanDeleteUpdate( "245211731" );
        registry.beginUpdate( PROPERTY_ID, update );
        listener.onUpdate( PROPERTY_ID, update );
        registry.commitUpdate( PROPERTY_ID, update );

        verify( dao, never() ).insertJob( any( PrepaidChargeJob.class ) );
        Map<String, ScheduledFuture<?>> pending = listener.getPendingOrphanReconcileByProperty();
        assertEquals( 1, pending.size() );
        assertTrue( pending.containsKey( PROPERTY_ID ) );
    }

    @Test
    public void onUpdate_cachedNonAssignedDelete_enqueuesWhenChargeable() throws Exception {
        CloudbedsCalendarEvent unassigned = bdcEvent( "245211731", "190514833", null );
        registry.onSnapshot( PROPERTY_ID, Collections.singletonList( unassigned ) );

        when( scraper.getReservation( webClient, "190514833" ) )
                .thenReturn( chargeableReservation( "190514833", LocalDate.now() ) );

        CloudbedsCalendarUpdate update = orphanDeleteUpdate( "245211731" );
        registry.beginUpdate( PROPERTY_ID, update );
        listener.onUpdate( PROPERTY_ID, update );
        registry.commitUpdate( PROPERTY_ID, update );

        ArgumentCaptor<PrepaidChargeJob> captor = ArgumentCaptor.forClass( PrepaidChargeJob.class );
        verify( dao, times( 1 ) ).insertJob( captor.capture() );
        assertEquals( "190514833", captor.getValue().getReservationId() );
        assertTrue( listener.getPendingOrphanReconcileByProperty().isEmpty() );
        verify( dao, never() ).insertJob( any( CreatePrepaidChargeJob.class ) );
    }

    private static Reservation chargeableReservation( String reservationId, LocalDate chargeAsOf ) {
        Reservation res = new Reservation();
        res.setReservationId( reservationId );
        res.setStatus( "confirmed" );
        res.setSourceName( "Booking.com" );
        res.setChannelPaymentType( "Channel" );
        res.setIsHotelCollectBooking( "0" );
        res.setBalanceDue( new BigDecimal( "42.75" ) );
        res.setThirdPartyIdentifier( "1234567890" );
        res.setFirstName( "Ada" );
        res.setLastName( "Lovelace" );
        res.setSpecialRequests(
                "You have received a virtual credit card for this reservation."
                        + "You may charge it as of " + chargeAsOf + ". "
                        + "The virtual card expires on 2027-12-01. You can charge 42.75 GBP until this expiration date." );
        return res;
    }

    private static CloudbedsCalendarUpdate orphanDeleteUpdate( String bookingRoomsId ) {
        CloudbedsCalendarUpdate update = new CloudbedsCalendarUpdate();
        update.setPayloadAction( "changes" );
        update.setDeleteSection( Collections.singletonMap(
                "NonAssignedReservations", Collections.singletonList( bookingRoomsId ) ) );
        return update;
    }

    private static CloudbedsCalendarEvent bdcEvent( String id, String bookingId, String roomId ) {
        Map<String, String> raw = new LinkedHashMap<>();
        raw.put( "id", id );
        raw.put( "booking_id", bookingId );
        raw.put( "type", "booked" );
        raw.put( "status", "confirmed" );
        raw.put( "booking_source", SOURCE_ID );
        raw.put( "is_hotel_collect_payment", "0" );
        raw.put( "balance_due", "42.75" );
        raw.put( "first_name", "Ada" );
        raw.put( "last_name", "Lovelace" );
        raw.put( "third_party_identifier", "1234567890" );
        if ( roomId != null ) {
            raw.put( "room_id", roomId );
        }
        return new CloudbedsCalendarEvent( raw );
    }

    private static void setField( Object target, String name, Object value ) throws Exception {
        Field field = BookingComPrepaidChargeEventListener.class.getDeclaredField( name );
        field.setAccessible( true );
        field.set( target, value );
    }
}
