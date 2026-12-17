import constellation.tools.math.TimedMetricsRecord;
import generators.PositionsFactory;
import generators.ReportFactory;
import network.Network;
import network.NetworkAnalyzer;
import satellite.tools.assets.entities.Position;
import satellite.tools.assets.entities.Satellite;
import satellite.tools.utils.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;

/**
 * Runs the Monte Carlo traffic simulation for one number of end devices: deploys the devices, generates
 * traffic, analyses collisions and stores the results with {@link ReportFactory}.
 *
 * <p>Units: time on air and sample step in milliseconds, average inter-arrival time in seconds,
 * duty cycle in percent, dates as ISO 8601 UTC strings.
 */
public class NetworkSimulator {

    Network network;
    NetworkAnalyzer networkAnalyzer;
    ReportFactory rf;
    PositionsFactory positionsFactory;

    // Simulator parameters
    private long timer;
    private boolean saveTransmissions = false;
    private boolean saveAccessIntervals = false;
    private boolean saveAnalysisDatasets = true;
    private boolean saveDestinations = false;
    private int numberOfRuns;
    private long seed = System.nanoTime();
    private String tag = "";
    private String trafficMode = "legacy";

    public void setTag(String tag) {
        this.tag = tag;
    }

    /**
     * "legacy": the original behaviour (silent time 100 ToA, Poisson rate ToA/IAT per second).
     * "corrected": silent time (100/DC - 1) ToA and Poisson rate 1/IAT per second, as described in the paper.
     * Must be called after setNetworkParameters.
     */
    public void setTrafficMode(String mode) {
        this.trafficMode = mode;
        if ("corrected".equals(mode)) {
            network.setDutyCycleSilentTimeMS(Math.round((100.0 / dutyCyclePercentage - 1.0) * timeOnAirMS));
            network.setFrameGenerationRate(1.0 / averageInterArrivalTime);
        } else if (!"legacy".equals(mode)) {
            throw new IllegalArgumentException("Unknown traffic mode " + mode);
        }
        Log.info("Traffic mode " + mode + ": silent time " + network.getDutyCycleSilentTimeMS()
                + " ms, frame generation rate " + network.getFrameGenerationRate() + " 1/s");
    }

    /** Base seed. Run r with N devices uses new Random(runSeed(seed, N, r)) for positions and traffic (SplitMix64-scrambled). */
    public void setSeed(long seed) {
        this.seed = seed;
    }

    public long getSeed() {
        return seed;
    }

    public static long runSeed(long seed, int nodes, int run) {
        // SplitMix64 finaliser: java.util.Random gives strongly correlated first draws for consecutive seeds.
        long z = seed * 1_000_003L + nodes * 10_007L + run + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    // Scenario parameters
    private List<Satellite> satellites;
    private String startTime;
    private String endTime;
    private double propagatorTimeStepSeconds;
    private double visibilityThresholdDegrees;
    private int numberOfNodes;
    private double centerLatDegrees;
    private double centerLongitudeDegrees;
    private double radiusDegrees;

    // Network parameters
    private double timeOnAirMS;
    private double dutyCyclePercentage;
    private double averageInterArrivalTime;
    private double sampleStepMS;

    // Debug parameters
    private boolean fakeContinuousCoverage = false;
    private boolean usePoissonProcessForNodes = false;

    public NetworkSimulator(String outputPath, String orekitDataPath) {
        network = new Network(orekitDataPath);
        networkAnalyzer = new NetworkAnalyzer();
        rf = new ReportFactory(outputPath);
    }

    public void setNetworkParameters(double timeOnAirMS, double dutyCyclePercentage, double averageInterArrivalTime, double sampleStepMS) {
        this.dutyCyclePercentage = dutyCyclePercentage;
        setDutyCycleSilentTime(dutyCyclePercentage);
        this.averageInterArrivalTime = averageInterArrivalTime;
        setTimeOnAirAndSampleStep(timeOnAirMS, sampleStepMS);
    }

    public void setScenarioParameters(String startTime, String endTime, double propagatorTimeStepSeconds, double visibilityThresholdDegrees) {
        this.startTime = startTime;
        this.endTime = endTime;
        this.network.setSimulationInterval(startTime, endTime);
        this.propagatorTimeStepSeconds = propagatorTimeStepSeconds;
        this.visibilityThresholdDegrees = visibilityThresholdDegrees;
        this.network.setVisibilityThresholdDegrees(visibilityThresholdDegrees);
        this.network.setTimeStepSeconds(propagatorTimeStepSeconds);
    }

    public void setTimeOnAirAndSampleStep(double timeOnAirMS, double sampleStepMS) {
        this.timeOnAirMS = timeOnAirMS;
        this.sampleStepMS = sampleStepMS;
        this.networkAnalyzer.setSampleStepMS(sampleStepMS);
        double avgFrameGenerationRate = (timeOnAirMS / 1000.0) / averageInterArrivalTime;
        this.network.setParams(timeOnAirMS, avgFrameGenerationRate);
    }

    public void setDutyCycleSilentTime(double dutyCyclePercentage) {
        this.network.setDutyCycleSilentTimeMS((long) ((100.0 - dutyCyclePercentage) * this.timeOnAirMS));
    }

    public void setDeploymentArea(double centerLatDegrees, double centerLongitudeDegrees, double radiusDegrees) {
        this.centerLatDegrees = centerLatDegrees;
        this.centerLongitudeDegrees = centerLongitudeDegrees;
        this.radiusDegrees = radiusDegrees;
        positionsFactory = new PositionsFactory(numberOfNodes, centerLatDegrees, centerLongitudeDegrees, radiusDegrees);
    }

    public void setSatellites(List<Satellite> satellites) {
        this.satellites = satellites;
        this.network.setSatellites(satellites);
    }

    private void deployNodes() {
        positionsFactory.setNOfNodes(numberOfNodes);
        ArrayList<Position> positions;
        if (usePoissonProcessForNodes) {
            positions = positionsFactory.generatePoissonPointProcessPositions(numberOfNodes);
        } else {
            positions = positionsFactory.generateUniformRandomPositions();
        }
        network.setEarthPositions(positions);
        Log.debug(numberOfNodes + " nodes deployed.");
    }

    @SuppressWarnings("unused")
    private void simulateContinuousCoverage() {
        Log.debug("Simulating traffic ! " + tic());
        network.simulateContinuousCoverage();
        Log.debug("Traffic simulation took " + toc() + " [ms.]");
    }

    private void simulateTraffic(List<TimedMetricsRecord> backOffTimeSeries, boolean limitDutyCycle) {
        Log.debug("Simulating traffic ! " + tic());
        network.simulateTraffic(backOffTimeSeries, limitDutyCycle);
        Log.debug("Traffic simulation took " + toc() + " [ms.]");
    }

    private void analyzeTraffic() {
        Log.debug("Analyzing traffic ! " + tic());
        networkAnalyzer.analyzeTraffic(network);
        Log.debug("Traffic Analysis took " + toc() + " [ms.]");
    }

    public void run(List<TimedMetricsRecord> backOffTimeSeries, boolean limitDutyCycle) {

        List<List<double[]>> analysisDataSets = new ArrayList<>();
        double averageTransmissionsPerTransmitter = 0;
        StringBuilder binRows = new StringBuilder(
                "scenario,traffic,N,run,run_seed,tau_s,rx_gw,rx_distinct,succ_gw,succ_distinct_legacy,rx_net,succ_net\n");
        StringBuilder runRows = new StringBuilder(
                "scenario,traffic,N,run,run_seed,n_tx,rate_terms_n,rate_terms_span_ms,toa_ms,succ_gw_total,succ_net_total,ms_deploy,ms_access_traffic,ms_analysis\n");

        printProgress(999);
        for (int run = 0; run < numberOfRuns; run++) {
            long rs = runSeed(seed, numberOfNodes, run);
            Random rng = new Random(rs);
            positionsFactory.setRandom(rng);
            network.setRandom(rng);
            long t0 = System.nanoTime();
            deployNodes();
            long t1 = System.nanoTime();
            simulateTraffic(backOffTimeSeries, limitDutyCycle);
            long t2 = System.nanoTime();
            analyzeTraffic();
            long t3 = System.nanoTime();
            analysisDataSets.add(networkAnalyzer.getDataPoints());
            List<double[]> dp = networkAnalyzer.getDataPoints();
            List<long[]> np = networkAnalyzer.getNetworkDataPoints();
            long sumGw = 0, sumNet = 0;
            for (int i = 0; i < dp.size(); i++) {
                double[] r = dp.get(i);
                long[] q = np.get(i);
                sumGw += (long) r[3];
                sumNet += q[1];
                binRows.append(tag).append(',').append(trafficMode).append(',').append(numberOfNodes).append(',')
                        .append(run).append(',').append(rs).append(',').append(r[0] / 1000.0).append(',')
                        .append((long) r[1]).append(',').append((long) r[2]).append(',').append((long) r[3]).append(',')
                        .append((long) r[4]).append(',').append(q[0]).append(',').append(q[1]).append('\n');
            }
            double[] rt = network.getTrafficFactory().getPooledRateTerms();
            runRows.append(tag).append(',').append(trafficMode).append(',').append(numberOfNodes).append(',')
                    .append(run).append(',').append(rs).append(',')
                    .append(network.getTrafficFactory().getTotalTransmissions()).append(',')
                    .append(rt[0]).append(',').append(rt[1]).append(',').append(timeOnAirMS).append(',')
                    .append(sumGw).append(',').append(sumNet).append(',')
                    .append((t1 - t0) / 1e6).append(',').append((t2 - t1) / 1e6).append(',').append((t3 - t2) / 1e6).append('\n');
            averageTransmissionsPerTransmitter += network.getTrafficFactory().getAverageTransmissionsPerTransmitter();
        }
        printProgress(100);

        averageTransmissionsPerTransmitter /= numberOfRuns;

        if (saveTransmissions) {
            Log.debug("Saving transmissions dataset for " + numberOfNodes + " nodes");
            rf.saveAsJSON(network.getTransmissions(), "TX_" + numberOfNodes + "N");
        }

        if (saveAccessIntervals) {
            Log.debug("Saving access intervals dataset for " + numberOfNodes + " nodes");
            rf.saveAsJSON(network.getAccessIntervals()
                    .stream().map(interval -> new long[]{interval.getFirstFrom(),
                            interval.getStart(), interval.getEnd(), interval.getToAssets().size()})
                    .collect(Collectors.toList()), "intervals_" + numberOfNodes + "N");
        }

        String base = numberOfNodes + "ED_" + ((int) sampleStepMS) + "ms_" + ((int) timeOnAirMS) + "ms_"
                + ((int) (satellites.get(0).getElements().getSemiMajorAxis() / 1000)) + "km";
        rf.saveText(binRows.toString(), base + "_bins.csv");
        rf.saveText(runRows.toString(), base + "_runs.csv");

        if (saveAnalysisDatasets) {
            Log.debug("Saving analysis datasets for " + numberOfNodes + " nodes");
            rf.saveAsJSON(analysisDataSets, numberOfNodes + "ED_" + ((int) sampleStepMS) + "ms_"
                    + ((int) timeOnAirMS) + "ms_"
                    + ((int) (satellites.get(0).getElements().getSemiMajorAxis() / 1000)) + "km");
            rf.saveAsJSON(averageTransmissionsPerTransmitter, "avg_tx_" + numberOfNodes + "N");
        }

        if (saveDestinations) {
            Log.debug("Saving destinations datasets for " + numberOfNodes + " nodes");
            rf.saveAsJSON(networkAnalyzer.getDestinations(), "destinations_" + numberOfNodes + "N");
        }
    }

    public void run() {
        run(null, false);
    }

    public void run(List<TimedMetricsRecord> backOffTimeSeries) {
        run(backOffTimeSeries, false);
    }

    public Network getNetwork() {
        return network;
    }

    public NetworkAnalyzer getNetworkAnalyzer() {
        return networkAnalyzer;
    }

    public void setSaveActions(boolean saveAccessIntervals, boolean saveAnalysisDatasets, boolean saveDestinations, boolean saveTransmissions) {
        this.saveAccessIntervals = saveAccessIntervals;
        this.saveAnalysisDatasets = saveAnalysisDatasets;
        this.saveDestinations = saveDestinations;
        this.saveTransmissions = saveTransmissions;
    }

    public void setNumberOfRuns(int numberOfRuns) {
        this.numberOfRuns = numberOfRuns;
    }

    public void setNumberOfNodes(int numberOfNodes) {
        this.numberOfNodes = numberOfNodes;
    }

    public double getAverageInterArrivalTime() {
        return averageInterArrivalTime;
    }

    public long tic() {
        timer = System.currentTimeMillis();
        return timer;
    }

    public long toc() {
        return System.currentTimeMillis() - timer;
    }

    public void printProgress(double percentage) {

        int progress = (int) percentage;

        if (percentage == 999) {
            System.out.print("Simulating | ToA = " + timeOnAirMS + " [ms] | sample step = "
                    + sampleStepMS + " [ms] | " + numberOfRuns + " runs >       ");
            return;
        }
        System.out.print("\b\b\b\b\b\b");
        if (progress % 2 == 0) {
            System.out.print("█");
        }
        System.out.printf(" %03d", progress);
        System.out.print(" %");
        if (percentage == 100) {
            System.out.println();
        }

    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append("Simulator Parameters:\n");
        sb.append("Timer: ").append(timer).append("\n");
        sb.append("Save Transmissions: ").append(saveTransmissions).append("\n");
        sb.append("Save Access Intervals: ").append(saveAccessIntervals).append("\n");
        sb.append("Save Analysis Datasets: ").append(saveAnalysisDatasets).append("\n");
        sb.append("Save Destinations: ").append(saveDestinations).append("\n");
        sb.append("Number of Runs: ").append(numberOfRuns).append("\n\n");

        sb.append("Scenario Parameters:\n");
        sb.append("Satellites: ").append("\n");
        for (Satellite satellite : satellites) {
            sb.append('\t').append(satellite.getElements().toString()).append("\n");
        }
        sb.append("Start Time: ").append(startTime).append("\n");
        sb.append("End Time: ").append(endTime).append("\n");
        sb.append("Propagator Time Step Seconds: ").append(propagatorTimeStepSeconds).append("\n");
        sb.append("Visibility Threshold Degrees: ").append(visibilityThresholdDegrees).append("\n");
        sb.append("Number of Nodes: ").append(numberOfNodes).append("\n");
        sb.append("Center Latitude Degrees: ").append(centerLatDegrees).append("\n");
        sb.append("Center Longitude Degrees: ").append(centerLongitudeDegrees).append("\n");
        sb.append("Radius Degrees: ").append(radiusDegrees).append("\n\n");

        sb.append("Network Parameters:\n");
        sb.append("Time On Air (ms): ").append(timeOnAirMS).append("\n");
        sb.append("Duty Cycle Percentage: ").append(dutyCyclePercentage).append("\n");
        sb.append("Average Inter-Arrival Time: ").append(averageInterArrivalTime).append("\n");
        sb.append("Sample Step (ms): ").append(sampleStepMS).append("\n\n");

        sb.append("Debug Parameters:\n");
        sb.append("Fake Continuous Coverage: ").append(fakeContinuousCoverage).append("\n");
        sb.append("Use Poisson Process for Nodes: ").append(usePoissonProcessForNodes).append("\n");

        return sb.toString();
    }
}
