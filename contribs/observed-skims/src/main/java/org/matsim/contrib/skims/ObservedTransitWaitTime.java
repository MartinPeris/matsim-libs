package org.matsim.contrib.skims;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.TransportMode;
import org.matsim.api.core.v01.events.PersonDepartureEvent;
import org.matsim.api.core.v01.events.PersonEntersVehicleEvent;
import org.matsim.api.core.v01.events.TransitDriverStartsEvent;
import org.matsim.api.core.v01.events.handler.PersonDepartureEventHandler;
import org.matsim.api.core.v01.events.handler.PersonEntersVehicleEventHandler;
import org.matsim.api.core.v01.events.handler.TransitDriverStartsEventHandler;
import org.matsim.api.core.v01.population.Person;
import org.matsim.core.api.experimental.events.VehicleArrivesAtFacilityEvent;
import org.matsim.core.api.experimental.events.handler.VehicleArrivesAtFacilityEventHandler;
import org.matsim.core.controler.events.IterationEndsEvent;
import org.matsim.core.controler.listener.IterationEndsListener;
import org.matsim.core.utils.collections.Tuple;
import org.matsim.pt.transitSchedule.api.Departure;
import org.matsim.pt.transitSchedule.api.TransitLine;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.pt.transitSchedule.api.TransitRouteStop;
import org.matsim.pt.transitSchedule.api.TransitSchedule;
import org.matsim.pt.transitSchedule.api.TransitStopFacility;
import org.matsim.vehicles.Vehicle;

import com.google.inject.Singleton;

/**
 * Wait times measured from the mobsim's own events, per line, route, stop and time bin.
 * <p>
 * A wait is the interval between a passenger departing on a pt leg and entering a transit vehicle:
 *
 * <pre>
 * wait = PersonEntersVehicleEvent.time - PersonDepartureEvent.time
 * </pre>
 *
 * measured from the moment the traveller becomes ready to board rather than from any scheduled time, so
 * it captures both a late service and a passenger left behind by a full one. It is attributed to the bin
 * the passenger arrived in, not the one they boarded in, because that is the bin a router looks up when
 * it asks what waiting to expect for someone arriving then.
 * <p>
 * The measurement descends from Sergio Ordonez's {@code eventsBasedPTRouter} contrib by way of
 * {@code PSimWaitTimeCalculator}. What is new here is that the result is damped across iterations,
 * offered to routing rather than to a surrogate mobsim, and reports an excess that is measured rather
 * than inferred.
 *
 * <h2>Two quantities, and why they are accumulated separately</h2>
 * {@link #waitTime} answers "how long will someone arriving at this stop wait?". {@link #excessWaitTime}
 * answers "how much of that does the router not already know about?". They are not the same question and
 * cannot be derived from one another.
 * <p>
 * The excess is accumulated per passenger, each against the wait the timetable promised <em>that</em>
 * passenger at the moment <em>they</em> arrived, and only then averaged. The alternative, subtracting an
 * average scheduled wait from an average observed wait, silently assumes travellers arrive at stops
 * uniformly at random. They do not: they read the timetable and turn up shortly before their service.
 * On an infrequent route that assumption manufactures an enormous fictitious saving. It did, measured at
 * -86 minutes mean excess across Berlin, which is what prompted the two accumulators.
 *
 * <h2>The fallback is the point</h2>
 * A stop and bin nobody boarded at yields, for {@link #waitTime}, the wait the timetable implies for a
 * passenger arriving at a uniformly random moment in that bin. That is the right expectation when
 * nothing whatever is known about who is asking. For {@link #excessWaitTime} an unobserved bin yields
 * exactly zero: nothing has been learned, so nothing is claimed. Neither ever returns infinity or NaN,
 * which is what lets a router consult them unconditionally, with no null checks and no special case for
 * the first iteration.
 *
 * <h2>Damping</h2>
 * The skim feeds the routing that generates the next iteration's traffic, so it sits inside a feedback
 * loop and can oscillate. Each bin is folded into its previous value at the end of the iteration with
 * {@code updateWeight}; see {@link MeanByTimeBin}. A bin with no observation this iteration keeps what
 * it had rather than decaying, because nothing was learned about it.
 *
 * @author Monash Healthy Active Cities
 */
@Singleton
public final class ObservedTransitWaitTime implements TransitWaitTime, PersonDepartureEventHandler,
		PersonEntersVehicleEventHandler, TransitDriverStartsEventHandler, VehicleArrivesAtFacilityEventHandler,
		IterationEndsListener {

	private static final double DAY = 24 * 3600.0;

	private final double binSize;
	private final int binCount;
	private final double updateWeight;

	private final Map<RouteStop, Bins> byRouteStop = new HashMap<>();

	private final Map<Id<Person>, Double> waitingSince = new HashMap<>();
	private final Map<Id<Vehicle>, Tuple<Id<TransitLine>, Id<TransitRoute>>> lineRouteOfVehicle = new HashMap<>();
	private final Map<Id<Vehicle>, Id<TransitStopFacility>> stopOfVehicle = new HashMap<>();

	public ObservedTransitWaitTime(TransitSchedule schedule, double binSize, double endTime, double updateWeight) {
		if (!(binSize > 0)) {
			throw new IllegalArgumentException("binSize must be positive, got " + binSize);
		}
		if (!(updateWeight > 0) || updateWeight > 1) {
			throw new IllegalArgumentException("updateWeight must be in (0, 1], got " + updateWeight);
		}
		this.binSize = binSize;
		this.updateWeight = updateWeight;
		this.binCount = Math.max(1, (int) Math.ceil(endTime / binSize));

		for (TransitLine line : schedule.getTransitLines().values()) {
			for (TransitRoute route : line.getRoutes().values()) {
				double[] departures = sortedDepartures(route);
				// A stop can appear more than once in a route. Berlin's Ringbahn is the clear case: the
				// S41 loop calls at the same facility twice per circuit, and keeping only one of the two
				// offsets tells passengers boarding at the other one that their service is hours away.
				// Every call at the facility is a chance to board, so every call belongs in the list.
				Map<Id<TransitStopFacility>, List<Double>> offsetsByStop = new HashMap<>();
				for (TransitRouteStop stop : route.getStops()) {
					offsetsByStop.computeIfAbsent(stop.getStopFacility().getId(), id -> new ArrayList<>())
							.add(stop.getArrivalOffset().or(stop::getDepartureOffset).seconds());
				}
				offsetsByStop.forEach((stopId, offsets) -> {
					double[] arrivals = new double[departures.length * offsets.size()];
					int i = 0;
					for (double offset : offsets) {
						for (double departure : departures) {
							arrivals[i++] = departure + offset;
						}
					}
					Arrays.sort(arrivals);
					byRouteStop.put(new RouteStop(line.getId(), route.getId(), stopId),
							new Bins(arrivals, meanWaitPerBin(arrivals), binCount));
				});
			}
		}
	}

	private static double[] sortedDepartures(TransitRoute route) {
		double[] departures = new double[route.getDepartures().size()];
		int index = 0;
		for (Departure departure : route.getDepartures().values()) {
			departures[index++] = departure.getDepartureTime();
		}
		Arrays.sort(departures);
		return departures;
	}

	/**
	 * The wait a passenger arriving at a uniformly random moment in each bin expects.
	 * <p>
	 * Not the wait at the bin's edge. Sampling the sawtooth at one instant makes the answer depend on
	 * where the arrivals fall relative to the bin boundary: a service every ten minutes read at the end
	 * of an hour-long bin gives exactly zero, every bin. Averaging over the bin gives half the headway
	 * for a regular service, which is the textbook result.
	 */
	private double[] meanWaitPerBin(double[] arrivals) {
		double[] waits = new double[binCount];
		for (int bin = 0; bin < binCount; bin++) {
			waits[bin] = meanScheduledWaitInBin(arrivals, binSize * bin, binSize * (bin + 1));
		}
		return waits;
	}

	private static double meanScheduledWaitInBin(double[] arrivals, double binStart, double binEnd) {
		if (arrivals.length == 0) {
			return 0.0;
		}
		double integral = 0.0;
		double from = binStart;
		while (from < binEnd) {
			double next = nextArrivalAtOrAfter(arrivals, from);
			if (next < from) {
				throw new IllegalStateException("next arrival " + next + " precedes " + from + "; this is a bug");
			}
			double to = Math.min(next, binEnd);
			if (to <= from) {
				from = Math.nextUp(from);
				continue;
			}
			integral += next * (to - from) - (to * to - from * from) / 2.0;
			from = to;
		}
		return integral / (binEnd - binStart);
	}

	/**
	 * The first arrival at or after {@code time}, wrapping to a following service day when today's have
	 * all gone.
	 * <p>
	 * The wrap counts whole days against {@code time}, not against midnight. A horizon running past 24 h,
	 * which MATSim's default 30 h qsim end time gives, can put {@code time} beyond tomorrow's first
	 * service too; returning that earlier arrival would hand the caller a value in its own past and the
	 * integration above would never terminate. That is not hypothetical: it hung a scenario whose only
	 * peculiarity is that its services start at 05:00.
	 */
	private static double nextArrivalAtOrAfter(double[] sortedArrivals, double time) {
		for (double arrival : sortedArrivals) {
			if (arrival >= time) {
				return arrival;
			}
		}
		double first = sortedArrivals[0];
		return first + Math.ceil((time - first) / DAY) * DAY;
	}

	/**
	 * What the timetable promised a passenger who arrived at exactly this moment, or NaN when the
	 * question has no answer.
	 * <p>
	 * It has no answer when the route has no scheduled call at this stop at or after the passenger's
	 * arrival: they boarded a service that was already running behind, and the timetable offers nothing
	 * further that day. Wrapping to tomorrow's first service would record that passenger as having
	 * saved a full day. That is not a rounding artefact but a swamping one: 2.8% of Berlin's bins,
	 * every one of them a single late-running suburban train, carried 94.7% of the city's total
	 * measured excess.
	 * <p>
	 * Such an observation is excluded from the excess rather than clamped. Its absolute wait is still
	 * recorded, because that did happen; it is the comparison with the timetable that is undefined, and
	 * inventing a number for it would be worse than having none.
	 */
	private static double scheduledWaitAt(double[] sortedArrivals, double time) {
		if (sortedArrivals.length == 0) {
			return Double.NaN;
		}
		double last = sortedArrivals[sortedArrivals.length - 1];
		if (time > last) {
			return Double.NaN;
		}
		return nextArrivalAtOrAfter(sortedArrivals, time) - time;
	}

	@Override
	public double waitTime(Id<TransitLine> lineId, Id<TransitRoute> routeId, Id<TransitStopFacility> stopId,
			double time) {
		Bins bins = byRouteStop.get(new RouteStop(lineId, routeId, stopId));
		if (bins == null) {
			// A line, route or stop absent from the schedule this skim was built on. Nothing is known
			// and no timetable fallback exists, so claim nothing rather than invent a wait.
			return 0.0;
		}
		int bin = MeanByTimeBin.binOf(time, binSize, binCount);
		return bins.observed.hasValue(bin) ? bins.observed.mean(bin) : bins.scheduledMeanByBin[bin];
	}

	@Override
	public double excessWaitTime(Id<TransitLine> lineId, Id<TransitRoute> routeId, Id<TransitStopFacility> stopId,
			double time) {
		Bins bins = byRouteStop.get(new RouteStop(lineId, routeId, stopId));
		if (bins == null) {
			return 0.0;
		}
		int bin = MeanByTimeBin.binOf(time, binSize, binCount);
		return bins.excess.hasValue(bin) ? bins.excess.mean(bin) : 0.0;
	}

	/** Every bin with a published value, for writing out. */
	List<SkimEntry> entries() {
		List<SkimEntry> out = new ArrayList<>();
		byRouteStop.forEach((key, bins) -> {
			for (int bin = 0; bin < binCount; bin++) {
				if (!bins.observed.hasValue(bin)) {
					continue;
				}
				out.add(new SkimEntry(key.line().toString(), key.route().toString(), key.stop().toString(),
						bin * binSize, bins.observed.publishedCount(bin), bins.observed.mean(bin),
						bins.scheduledMeanByBin[bin], bins.excess.hasValue(bin) ? bins.excess.mean(bin) : 0.0));
			}
		});
		return out;
	}

	/**
	 * One published bin. {@code excess} is measured per passenger against their own scheduled departure;
	 * it is deliberately NOT {@code observed - scheduledUniformArrival}, which would describe two
	 * different populations.
	 */
	record SkimEntry(String line, String route, String stop, double binStart, int observations, double observed,
			double scheduledUniformArrival, double excess) {
	}

	/** Observations recorded this iteration, before damping. For tests and reporting. */
	int observationCount(Id<TransitLine> lineId, Id<TransitRoute> routeId, Id<TransitStopFacility> stopId,
			double time) {
		Bins bins = byRouteStop.get(new RouteStop(lineId, routeId, stopId));
		return bins == null ? 0 : bins.observed.count(MeanByTimeBin.binOf(time, binSize, binCount));
	}

	@Override
	public void notifyIterationEnds(IterationEndsEvent event) {
		for (Bins bins : byRouteStop.values()) {
			bins.observed.consolidate(updateWeight);
			bins.excess.consolidate(updateWeight);
		}
	}

	@Override
	public void reset(int iteration) {
		waitingSince.clear();
		lineRouteOfVehicle.clear();
		stopOfVehicle.clear();
	}

	@Override
	public void handleEvent(TransitDriverStartsEvent event) {
		lineRouteOfVehicle.put(event.getVehicleId(), new Tuple<>(event.getTransitLineId(), event.getTransitRouteId()));
	}

	@Override
	public void handleEvent(VehicleArrivesAtFacilityEvent event) {
		if (lineRouteOfVehicle.containsKey(event.getVehicleId())) {
			stopOfVehicle.put(event.getVehicleId(), event.getFacilityId());
		}
	}

	@Override
	public void handleEvent(PersonDepartureEvent event) {
		if (TransportMode.pt.equals(event.getLegMode())) {
			waitingSince.putIfAbsent(event.getPersonId(), event.getTime());
		}
	}

	@Override
	public void handleEvent(PersonEntersVehicleEvent event) {
		Double since = waitingSince.remove(event.getPersonId());
		if (since == null) {
			return;
		}
		Tuple<Id<TransitLine>, Id<TransitRoute>> lineRoute = lineRouteOfVehicle.get(event.getVehicleId());
		Id<TransitStopFacility> stopId = stopOfVehicle.get(event.getVehicleId());
		if (lineRoute == null || stopId == null) {
			// Not a transit vehicle, or one that has not yet called at a stop: no wait to attribute.
			return;
		}
		Bins bins = byRouteStop.get(new RouteStop(lineRoute.getFirst(), lineRoute.getSecond(), stopId));
		if (bins == null) {
			return;
		}
		int bin = MeanByTimeBin.binOf(since, binSize, binCount);
		double observedWait = event.getTime() - since;
		bins.observed.add(bin, observedWait);
		// This passenger's own excess, against the service the timetable promised them at the moment
		// they arrived. Averaging these is the only way the mean excess describes one population.
		double scheduledWait = scheduledWaitAt(bins.arrivals, since);
		if (!Double.isNaN(scheduledWait)) {
			bins.excess.add(bin, observedWait - scheduledWait);
		}
	}

	private record RouteStop(Id<TransitLine> line, Id<TransitRoute> route, Id<TransitStopFacility> stop) {
	}

	/** Everything held per line, route and stop: the timetable it runs to, and what was measured. */
	private static final class Bins {
		private final double[] arrivals;
		private final double[] scheduledMeanByBin;
		private final MeanByTimeBin observed;
		private final MeanByTimeBin excess;

		Bins(double[] arrivals, double[] scheduledMeanByBin, int binCount) {
			this.arrivals = arrivals;
			this.scheduledMeanByBin = scheduledMeanByBin;
			this.observed = new MeanByTimeBin(binCount);
			this.excess = new MeanByTimeBin(binCount);
		}
	}
}
