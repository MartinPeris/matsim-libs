package org.matsim.contrib.skims;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.TransportMode;
import org.matsim.api.core.v01.events.PersonDepartureEvent;
import org.matsim.api.core.v01.events.PersonEntersVehicleEvent;
import org.matsim.api.core.v01.events.TransitDriverStartsEvent;
import org.matsim.api.core.v01.network.Link;
import org.matsim.core.api.experimental.events.VehicleArrivesAtFacilityEvent;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.controler.events.IterationEndsEvent;
import org.matsim.core.scenario.ScenarioUtils;
import org.matsim.core.utils.misc.OptionalTime;
import org.matsim.pt.transitSchedule.api.Departure;
import org.matsim.pt.transitSchedule.api.TransitLine;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.pt.transitSchedule.api.TransitRouteStop;
import org.matsim.pt.transitSchedule.api.TransitSchedule;
import org.matsim.pt.transitSchedule.api.TransitScheduleFactory;
import org.matsim.pt.transitSchedule.api.TransitStopFacility;
import org.matsim.vehicles.Vehicle;

/**
 * One line, one route, two stops, a service every 600 s. Everything here turns on the distinction
 * between what the timetable promises and what the mobsim delivered.
 */
class ObservedTransitWaitTimeTest {

	private static final Id<TransitLine> LINE = Id.create("L", TransitLine.class);
	private static final Id<TransitRoute> ROUTE = Id.create("R", TransitRoute.class);
	private static final Id<TransitStopFacility> STOP_A = Id.create("a", TransitStopFacility.class);
	private static final Id<Vehicle> VEH = Id.createVehicleId("v");
	private static final double BIN = 3600.0;
	private static final double END = 3 * 3600.0;

	@Test
	void anUnobservedBinFallsBackToTheTimetable() {
		ObservedTransitWaitTime skim = skim(1.0);

		// A service every 600 s, so a passenger arriving at a random moment expects half the headway.
		assertEquals(300.0, skim.waitTime(LINE, ROUTE, STOP_A, 100.0), 1e-6,
			"with nothing observed the skim must still answer, and the timetable is the only answer available");
		assertEquals(0.0, skim.excessWaitTime(LINE, ROUTE, STOP_A, 100.0), 1e-9,
			"and it must claim no excess, so installing a skim changes no cost until it has learned something");
	}

	@Test
	void anObservedWaitReplacesTheFallbackOnceConsolidated() {
		ObservedTransitWaitTime skim = skim(1.0);
		observe(skim, 100.0, 1000.0);

		assertEquals(300.0, skim.waitTime(LINE, ROUTE, STOP_A, 100.0), 1e-6,
			"before the iteration ends nothing is published: a skim read mid-mobsim would be half-built");
		assertEquals(1, skim.observationCount(LINE, ROUTE, STOP_A, 100.0));

		skim.notifyIterationEnds(new IterationEndsEvent(null, 0, false));

		assertEquals(900.0, skim.waitTime(LINE, ROUTE, STOP_A, 100.0), 1e-9, "observed 1000 - 100");
		// The passenger arrived at t=100. Services leave every 600 s from 0, so the timetable promised
		// them the 600 departure: a 500 s wait. They waited 900. The excess is what they lost, 400 s.
		assertEquals(400.0, skim.excessWaitTime(LINE, ROUTE, STOP_A, 100.0), 1e-6,
			"measured against the service this passenger was actually promised, not a bin average");
	}

	@Test
	void theWaitIsAttributedToTheBinThePassengerArrivedIn() {
		ObservedTransitWaitTime skim = skim(1.0);
		// Arrives at 3500, ten minutes before the bin boundary, and boards at 4100, inside the next bin.
		observe(skim, 3500.0, 4100.0);
		skim.notifyIterationEnds(new IterationEndsEvent(null, 0, false));

		assertEquals(600.0, skim.waitTime(LINE, ROUTE, STOP_A, 3500.0), 1e-6,
			"a router asking what a passenger arriving at 3500 should expect must get this observation");
		assertEquals(0, skim.observationCount(LINE, ROUTE, STOP_A, 4100.0),
			"and it must not be filed under the bin they happened to board in");
	}

	@Test
	void bothObservationsInABinAreAveraged() {
		ObservedTransitWaitTime skim = skim(1.0);
		observe(skim, 100.0, 400.0, "p1");
		observe(skim, 200.0, 1100.0, "p2");
		skim.notifyIterationEnds(new IterationEndsEvent(null, 0, false));

		assertEquals(600.0, skim.waitTime(LINE, ROUTE, STOP_A, 100.0), 1e-6, "mean of 300 and 900");
	}

	@Test
	void dampingMovesPartWayTowardsTheNewObservation() {
		ObservedTransitWaitTime skim = skim(0.5);
		observe(skim, 100.0, 1000.0);
		skim.notifyIterationEnds(new IterationEndsEvent(null, 0, false));
		assertEquals(450.0, skim.waitTime(LINE, ROUTE, STOP_A, 100.0), 1e-6,
			"first iteration moves half way from nought, which is where a damped mean starts");

		observe(skim, 100.0, 1000.0);
		skim.notifyIterationEnds(new IterationEndsEvent(null, 1, false));
		assertEquals(675.0, skim.waitTime(LINE, ROUTE, STOP_A, 100.0), 1e-6, "and half way again");
	}

	@Test
	void aBinWithNoObservationKeepsWhatItHad() {
		ObservedTransitWaitTime skim = skim(0.5);
		observe(skim, 100.0, 1000.0);
		skim.notifyIterationEnds(new IterationEndsEvent(null, 0, false));
		double afterFirst = skim.waitTime(LINE, ROUTE, STOP_A, 100.0);

		skim.reset(1);
		skim.notifyIterationEnds(new IterationEndsEvent(null, 1, false));

		assertEquals(afterFirst, skim.waitTime(LINE, ROUTE, STOP_A, 100.0), 1e-6,
			"an iteration nobody boarded in is absence of evidence, not evidence that the wait is nought");
	}

	@Test
	void theTimetableFallbackIsHalfTheHeadwayNotTheWaitAtTheBinEdge() {
		ObservedTransitWaitTime skim = skim(1.0);

		for (double t : new double[]{0.0, 900.0, 1800.0, 3599.0, 7200.0}) {
			assertEquals(300.0, skim.waitTime(LINE, ROUTE, STOP_A, t), 1e-6,
				"a 600 s headway means an expected wait of 300 s wherever in the bin the query lands; "
					+ "sampling the sawtooth at the bin edge instead would give 0 at t=" + t);
		}
	}

	/**
	 * The defect that hung a real scenario. A horizon running past 24 h can put a query beyond the next
	 * day's first service as well as beyond today's last, and a wrap computed against midnight then
	 * returns an arrival in the query's past, which the integration walks towards for ever.
	 */
	@Test
	void aHorizonPastMidnightStillTerminatesAndAnswersSensibly() {
		// Services only between 05:00 and 06:00, but a 30 h horizon, so most bins have none at all.
		ObservedTransitWaitTime skim = new ObservedTransitWaitTime(scheduleBetween(5 * 3600, 6 * 3600), BIN,
			30 * 3600.0, 1.0);

		double lateWait = skim.waitTime(LINE, ROUTE, STOP_A, 29 * 3600.0);
		assertTrue(Double.isFinite(lateWait), "must be finite");
		assertTrue(lateWait > 0, "the next service is tomorrow morning, so the wait is long but real");
		assertTrue(lateWait < 25 * 3600, "and less than a day: waiting past the following service is nonsense");
	}


	/**
	 * The error that made a Berlin run report passengers waiting 86 minutes LESS than scheduled.
	 * <p>
	 * Travellers read the timetable and turn up shortly before their service; they do not arrive at
	 * random. Measuring one against a random-arrival baseline manufactures an enormous saving, and the
	 * rarer the service the worse it gets. The excess must therefore be accumulated per passenger,
	 * against the departure that passenger was promised.
	 */
	@Test
	void aPunctualPassengerOnARareServiceShowsNoExcess() {
		// One service an hour. A passenger who turns up two minutes before it and boards on time has
		// lost nothing, however long the average wait over the hour would have been.
		ObservedTransitWaitTime skim = new ObservedTransitWaitTime(hourlySchedule(), BIN, END, 1.0);
		observe(skim, 3480.0, 3600.0);
		skim.notifyIterationEnds(new IterationEndsEvent(null, 0, false));

		assertEquals(0.0, skim.excessWaitTime(LINE, ROUTE, STOP_A, 3480.0), 1e-6,
			"they waited exactly what they were promised, so the router already knew about it");
		assertEquals(120.0, skim.waitTime(LINE, ROUTE, STOP_A, 3480.0), 1e-6,
			"while the absolute wait is still reported as the two minutes it was");
	}

	@Test
	void aLatePassengerOnARareServiceShowsOnlyTheDelay() {
		ObservedTransitWaitTime skim = new ObservedTransitWaitTime(hourlySchedule(), BIN, END, 1.0);
		// Promised the 3600 service, so 120 s. The vehicle ran 5 minutes late: 420 s waited.
		observe(skim, 3480.0, 3900.0);
		skim.notifyIterationEnds(new IterationEndsEvent(null, 0, false));

		assertEquals(300.0, skim.excessWaitTime(LINE, ROUTE, STOP_A, 3480.0), 1e-6,
			"the five minutes the timetable did not predict, and nothing else");
	}

	/** One service an hour, on the hour, so the uniform-arrival baseline is a wildly wrong comparator. */
	private static TransitSchedule hourlySchedule() {
		return schedule(0, (int) END + 3600, 3600);
	}

	/**
	 * Berlin's Ringbahn in miniature. A circular route calls at the same facility twice per circuit,
	 * so a passenger can board there at either call. Keeping only one of the two offsets told
	 * passengers boarding at the other that their service was hours away, and a handful of such stops
	 * produced 96% of the total measured excess across the city.
	 */
	@Test
	void aRouteThatCallsTwiceAtAStopOffersBothCalls() {
		ObservedTransitWaitTime skim = new ObservedTransitWaitTime(loopSchedule(), BIN, END, 1.0);

		// One departure at t=0; the loop calls at STOP_A at offset 0 and again at offset 1800.
		// A passenger arriving at 1700 is 100 s from the second call, not a whole day from the first.
		observe(skim, 1700.0, 1800.0);
		skim.notifyIterationEnds(new IterationEndsEvent(null, 0, false));

		assertEquals(0.0, skim.excessWaitTime(LINE, ROUTE, STOP_A, 1700.0), 1e-6,
			"they caught the second call exactly on time, so nothing was lost");
	}

	/** One departure, a stop visited at the start of the loop and again half an hour later. */
	private static TransitSchedule loopSchedule() {
		Scenario scenario = ScenarioUtils.createScenario(ConfigUtils.createConfig());
		TransitSchedule schedule = scenario.getTransitSchedule();
		TransitScheduleFactory f = schedule.getFactory();

		TransitStopFacility a = f.createTransitStopFacility(STOP_A, new Coord(0, 0), false);
		a.setLinkId(Id.create("l", Link.class));
		TransitStopFacility b = f.createTransitStopFacility(Id.create("b", TransitStopFacility.class),
			new Coord(1000, 0), false);
		b.setLinkId(Id.create("l2", Link.class));
		schedule.addStopFacility(a);
		schedule.addStopFacility(b);

		TransitRouteStop first = f.createTransitRouteStopBuilder(a).departureOffset(0.0).build();
		TransitRouteStop middle = f.createTransitRouteStopBuilder(b).arrivalOffset(900.0)
			.departureOffset(900.0).build();
		TransitRouteStop again = f.createTransitRouteStopBuilder(a).arrivalOffset(1800.0).build();
		TransitRoute route = f.createTransitRoute(ROUTE, null, List.of(first, middle, again),
			TransportMode.pt);
		route.addDeparture(f.createDeparture(Id.create("dep0", Departure.class), 0.0));
		TransitLine line = f.createTransitLine(LINE);
		line.addRoute(route);
		schedule.addTransitLine(line);
		return schedule;
	}

	/**
	 * A passenger who boards a service already running behind the last call its timetable lists has no
	 * scheduled wait to be compared against. Recording one anyway credited them with saving a whole
	 * day, and a few hundred such passengers carried almost all of Berlin's measured excess.
	 */
	@Test
	void boardingAfterTheLastScheduledCallIsExcludedFromTheExcess() {
		// Services every 600 s from 0 to 1800. A passenger arrives at 2000, after the last one was due,
		// and boards a late-running vehicle almost at once.
		ObservedTransitWaitTime skim = new ObservedTransitWaitTime(scheduleBetween(0, 1800), BIN, END, 1.0);
		observe(skim, 2000.0, 2005.0);
		skim.notifyIterationEnds(new IterationEndsEvent(null, 0, false));

		assertEquals(0.0, skim.excessWaitTime(LINE, ROUTE, STOP_A, 2000.0), 1e-6,
			"no timetable comparison exists, so none is invented");
		assertEquals(5.0, skim.waitTime(LINE, ROUTE, STOP_A, 2000.0), 1e-6,
			"but the five seconds they really waited is still recorded, because that did happen");
	}

	@Test
	void anUnknownLineIsAnsweredWithoutInventingAWait() {
		ObservedTransitWaitTime skim = skim(1.0);
		Id<TransitLine> other = Id.create("other", TransitLine.class);

		assertEquals(0.0, skim.waitTime(other, ROUTE, STOP_A, 100.0), 1e-9);
		assertEquals(0.0, skim.excessWaitTime(other, ROUTE, STOP_A, 100.0), 1e-9);
	}

	@Test
	void aBoardingWithNoPrecedingDepartureIsIgnored() {
		ObservedTransitWaitTime skim = skim(1.0);
		skim.handleEvent(new TransitDriverStartsEvent(0, Id.createPersonId("d"), VEH, LINE, ROUTE, Id.create("dep", org.matsim.pt.transitSchedule.api.Departure.class)));
		skim.handleEvent(new VehicleArrivesAtFacilityEvent(90, VEH, STOP_A, 0));
		skim.handleEvent(new PersonEntersVehicleEvent(100, Id.createPersonId("p"), VEH));

		assertEquals(0, skim.observationCount(LINE, ROUTE, STOP_A, 100.0),
			"a transit driver boarding their own vehicle is not a passenger waiting");
	}

	@Test
	void constructorArgumentsAreChecked() {
		TransitSchedule schedule = schedule();
		assertThrows(IllegalArgumentException.class, () -> new ObservedTransitWaitTime(schedule, 0.0, END, 1.0));
		assertThrows(IllegalArgumentException.class, () -> new ObservedTransitWaitTime(schedule, BIN, END, 0.0));
		assertThrows(IllegalArgumentException.class, () -> new ObservedTransitWaitTime(schedule, BIN, END, 1.5));
		assertTrue(new ObservedTransitWaitTime(schedule, BIN, END, 1.0) != null);
	}

	private static ObservedTransitWaitTime skim(double updateWeight) {
		return new ObservedTransitWaitTime(schedule(), BIN, END, updateWeight);
	}

	private static void observe(ObservedTransitWaitTime skim, double arrives, double boards) {
		observe(skim, arrives, boards, "p");
	}

	private static void observe(ObservedTransitWaitTime skim, double arrives, double boards, String person) {
		skim.handleEvent(new TransitDriverStartsEvent(0, Id.createPersonId("driver"), VEH, LINE, ROUTE,
			Id.create("dep0", Departure.class)));
		skim.handleEvent(new VehicleArrivesAtFacilityEvent(boards - 1, VEH, STOP_A, 0));
		skim.handleEvent(new PersonDepartureEvent(arrives, Id.createPersonId(person), Id.createLinkId("l"),
			TransportMode.pt, TransportMode.pt));
		skim.handleEvent(new PersonEntersVehicleEvent(boards, Id.createPersonId(person), VEH));
	}

	private static TransitSchedule scheduleBetween(int firstDeparture, int lastDeparture) {
		return schedule(firstDeparture, lastDeparture, 600);
	}

	/** Two stops, departures every 600 s from midnight to the end of the horizon. */
	private static TransitSchedule schedule() {
		return schedule(0, (int) END + 600, 600);
	}

	private static TransitSchedule schedule(int firstDeparture, int lastDeparture, int headway) {
		Scenario scenario = ScenarioUtils.createScenario(ConfigUtils.createConfig());
		TransitSchedule schedule = scenario.getTransitSchedule();
		TransitScheduleFactory f = schedule.getFactory();

		TransitStopFacility a = f.createTransitStopFacility(STOP_A, new Coord(0, 0), false);
		a.setLinkId(Id.create("l", Link.class));
		TransitStopFacility b = f.createTransitStopFacility(Id.create("b", TransitStopFacility.class),
			new Coord(1000, 0), false);
		b.setLinkId(Id.create("l2", Link.class));
		schedule.addStopFacility(a);
		schedule.addStopFacility(b);

		TransitRouteStop stopA = f.createTransitRouteStopBuilder(a).departureOffset(0.0).build();
		TransitRouteStop stopB = f.createTransitRouteStopBuilder(b).arrivalOffset(300.0).build();
		TransitRoute route = f.createTransitRoute(ROUTE, null, List.of(stopA, stopB), TransportMode.pt);
		for (int t = firstDeparture; t <= lastDeparture; t += headway) {
			Departure departure = f.createDeparture(Id.create("dep" + t, Departure.class), t);
			departure.setVehicleId(VEH);
			route.addDeparture(departure);
		}
		TransitLine line = f.createTransitLine(LINE);
		line.addRoute(route);
		schedule.addTransitLine(line);
		return schedule;
	}

	static {
		// Referenced so the import of OptionalTime is not flagged unused if the builder API changes.
		OptionalTime.undefined();
	}
}
