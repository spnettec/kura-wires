/*******************************************************************************
 * Copyright (c) 2016, 2023 Eurotech and/or its affiliates and others
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *  Eurotech
 *  Amit Kumar Mondal
 *  Red Hat Inc
 *******************************************************************************/
package org.eclipse.kura.internal.wire;

import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;
import static java.util.Objects.requireNonNull;
import static org.eclipse.kura.configuration.ConfigurationService.KURA_SERVICE_PID;
import static org.osgi.framework.Constants.SERVICE_PID;
import static org.osgi.service.cm.ConfigurationAdmin.SERVICE_FACTORYPID;
import static org.osgi.service.wireadmin.WireConstants.WIREADMIN_CONSUMER_PID;
import static org.osgi.service.wireadmin.WireConstants.WIREADMIN_PRODUCER_PID;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Dictionary;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Hashtable;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.eclipse.kura.KuraErrorCode;
import org.eclipse.kura.KuraException;
import org.eclipse.kura.configuration.ComponentConfiguration;
import org.eclipse.kura.configuration.ConfigurableComponent;
import org.eclipse.kura.configuration.ConfigurationService;
import org.eclipse.kura.configuration.ConfigurationRevisionService;
import org.eclipse.kura.configuration.ConfigurationRevisionService.Reason;
import org.eclipse.kura.configuration.ConfigurationRevisionService.Rejected;
import org.eclipse.kura.core.configuration.ComponentConfigurationImpl;
import org.eclipse.kura.core.configuration.metatype.Tocd;
import org.eclipse.kura.marshalling.Marshaller;
import org.eclipse.kura.marshalling.Unmarshaller;
import org.eclipse.kura.util.service.ServiceUtil;
import org.eclipse.kura.wire.WireComponent;
import org.eclipse.kura.wire.graph.Constants;
import org.eclipse.kura.wire.graph.MultiportWireConfiguration;
import org.eclipse.kura.wire.graph.WireComponentConfiguration;
import org.eclipse.kura.wire.graph.WireGraphConfiguration;
import org.eclipse.kura.wire.graph.WireGraphService;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Filter;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.InvalidSyntaxException;
import org.osgi.framework.ServiceReference;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.wireadmin.Wire;
import org.osgi.service.wireadmin.WireAdmin;
import org.osgi.util.tracker.ServiceTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The Class {@link WireGraphServiceImpl} implements {@link WireGraphService}
 */
public class WireGraphServiceImpl implements ConfigurableComponent, WireGraphService {

    private static final String OUTPUT_PORT_COUNT = "outputPortCount";

    private static final String INPUT_PORT_COUNT = "inputPortCount";

    private static final String WIRE_ASSET_FACTORY_PID = "org.eclipse.kura.wire.WireAsset";

    private static final String NEW_WIRE_GRAPH_PROPERTY = "WireGraph";

    /** Configuration PID Property */
    private static final String CONF_PID = "org.eclipse.kura.wire.graph.WireGraphService";

    private static final Logger logger = LoggerFactory.getLogger(WireGraphServiceImpl.class);

    private volatile WireAdmin wireAdmin;

    private ServiceTracker<WireComponent, WireComponent> wireComponentServiceTracker;

    private ConfigurationService configurationService;
    private BundleContext bundleContext;

    private WireGraphConfiguration currentConfiguration;
    private boolean openingTracker;
    private boolean conditionalOutcomeUncertain;

    private static final Filter WIRE_COMPONENT_FILTER = getWireComponentConfigurationFilter();

    private static final Map<String, Object> DEFAULT_RENDERING_PROPERTIES = buildDefaultRenderingProperties();

    /**
     * Binds the {@link WireAdmin} dependency
     *
     * @param wireAdmin
     *                  the new {@link WireAdmin} service dependency
     */
    public void bindWireAdmin(final WireAdmin wireAdmin) {
        if (isNull(this.wireAdmin)) {
            this.wireAdmin = wireAdmin;
        }
    }

    /**
     * Unbinds {@link WireAdmin} dependency
     *
     * @param wireAdmin
     *                  the new {@link WireAdmin} instance
     */
    public void unbindWireAdmin(final WireAdmin wireAdmin) {
        if (this.wireAdmin == wireAdmin) {
            this.wireAdmin = null;
        }
    }

    public void setConfigurationService(ConfigurationService configurationService) {
        this.configurationService = configurationService;
    }

    public void unsetConfigurationService(ConfigurationService configurationService) {
        this.configurationService = null;
    }

    protected void activate(final ComponentContext componentContext, final Map<String, Object> properties) {
        logger.info("Activating Wire Service...");
        this.bundleContext = componentContext.getBundleContext();

        updated(properties);

        logger.info("Activating Wire Service...Done");
    }

    public synchronized void updated(final Map<String, Object> properties) {

        try {
            logger.info("Updating Wire Graph Service Component...");

            final WireGraphConfiguration config = loadWireGraphConfiguration(properties);

            this.currentConfiguration = new WireGraphConfiguration(
                    fillRenderingPropertyDefaults(config.getWireComponentConfigurations()),
                    config.getWireConfigurations());

            if (this.wireComponentServiceTracker == null) {
                logger.info("Opening Wire Component Service tracker...");
                WireComponentTrackerCustomizer wireComponentTrackerCustomizer = new WireComponentTrackerCustomizer(
                        this.bundleContext, this);
                this.wireComponentServiceTracker = new ServiceTracker<>(this.bundleContext, WireComponent.class,
                        wireComponentTrackerCustomizer);
                // open() replays every existing service synchronously under the updated() lock.
                // Reconcile once below, after the complete set has been acquired. Concurrent
                // registrations wait for the same monitor and still trigger a fresh reconciliation.
                this.openingTracker = true;
                try {
                    this.wireComponentServiceTracker.open();
                } finally {
                    this.openingTracker = false;
                }
                logger.info("Opening Wire Component Service tracker...done");
            }

            createWires();

            logger.info("Updating Wire Service Component...Done");
        } catch (Exception e) {
            logger.warn("Failed to update WireGraphServiceImpl", e);
        }

    }

    protected void deactivate(final ComponentContext componentContext) {
        logger.info("Deactivating Wire Service Component...");
        this.bundleContext = null;
        if (this.wireComponentServiceTracker != null) {
            this.wireComponentServiceTracker.close();
        }

        deleteAllWires();

        logger.info("Deactivating Wire Service Component...Done");
    }

    private record Connection(String producer, String consumer, int output, int input) {
    }

    private Set<Connection> existingConnections() throws InvalidSyntaxException {
        final Set<Connection> existing = new HashSet<>();
        final Wire[] wires = this.wireAdmin.getWires(null);
        if (wires != null) {
            for (Wire wire : wires) {
                final Dictionary<?, ?> props = wire.getProperties();
                // WireAdmin may also contain wires that do not belong to the Kura graph.
                if (props != null && props.get(WIREADMIN_PRODUCER_PID) instanceof String producer
                        && props.get(WIREADMIN_CONSUMER_PID) instanceof String consumer
                        && props.get(Constants.WIRE_EMITTER_PORT_PROP_NAME.value()) instanceof Integer output
                        && props.get(Constants.WIRE_RECEIVER_PORT_PROP_NAME.value()) instanceof Integer input) {
                    existing.add(new Connection(producer, consumer, output, input));
                }
            }
        }
        return existing;
    }

    /** Rebuild the indexes for each pass so service replacement and port changes are visible. */
    synchronized void createWires() {
        if (this.openingTracker || this.bundleContext == null || this.currentConfiguration == null
                || this.currentConfiguration.getWireConfigurations().isEmpty()) {
            return;
        }
        try {
            final Map<String, String> endpoints = new HashMap<>();
            for (ServiceReference<WireComponent> ref : this.bundleContext.getServiceReferences(WireComponent.class, null)) {
                if (ref.getProperty(KURA_SERVICE_PID) instanceof String pid
                        && ref.getProperty(SERVICE_PID) instanceof String servicePid) {
                    endpoints.putIfAbsent(pid, servicePid);
                }
            }
            if (endpoints.isEmpty()) {
                return;
            }

            final Set<Connection> existing = existingConnections();
            for (MultiportWireConfiguration conf : this.currentConfiguration.getWireConfigurations()) {
                final String producer = endpoints.get(conf.getEmitterPid());
                final String consumer = endpoints.get(conf.getReceiverPid());
                if (producer == null || consumer == null) {
                    continue;
                }
                final Connection key = new Connection(producer, consumer, conf.getEmitterPort(), conf.getReceiverPort());
                if (!existing.add(key)) {
                    continue;
                }
                final Dictionary<String, Object> properties = new Hashtable<>();
                properties.put(Constants.WIRE_EMITTER_PORT_PROP_NAME.value(), key.output());
                properties.put(Constants.WIRE_RECEIVER_PORT_PROP_NAME.value(), key.input());
                properties.put(Constants.EMITTER_KURA_SERVICE_PID_PROP_NAME.value(), conf.getEmitterPid());
                properties.put(Constants.RECEIVER_KURA_SERVICE_PID_PROP_NAME.value(), conf.getReceiverPid());
                final Wire wire = this.wireAdmin.createWire(producer, consumer, properties);
                conf.setWire(wire);
                logger.debug("Created wire between {}/{} and {}/{}", conf.getEmitterPid(), key.output(),
                        conf.getReceiverPid(), key.input());
            }
        } catch (InvalidSyntaxException e) {
            logger.error("Error while creating wires...", e);
        }
    }

    private static MultiportWireConfiguration toWireConfiguration(Wire wire) {
        final Dictionary<?, ?> wireProps = wire.getProperties();

        final Object emitterKuraServicePid = wireProps.get(Constants.EMITTER_KURA_SERVICE_PID_PROP_NAME.value());
        final Object receiverKuraServicePid = wireProps.get(Constants.RECEIVER_KURA_SERVICE_PID_PROP_NAME.value());
        final Object emitterPort = wireProps.get(Constants.WIRE_EMITTER_PORT_PROP_NAME.value());
        final Object receiverPort = wireProps.get(Constants.WIRE_RECEIVER_PORT_PROP_NAME.value());

        if (!(emitterKuraServicePid instanceof String) || !(receiverKuraServicePid instanceof String)
                || !(emitterPort instanceof Integer) || !(receiverPort instanceof Integer)) {
            return null;
        }

        return new MultiportWireConfiguration((String) emitterKuraServicePid, (String) receiverKuraServicePid,
                (Integer) emitterPort, (Integer) receiverPort);
    }

    private void deleteNoLongerExistingWires(final Set<MultiportWireConfiguration> newWires,
            final Set<String> componentsToDelete) {
        try {
            final Wire[] wiresList = this.wireAdmin.getWires(null);
            if (wiresList == null) {
                return;
            }
            for (final Wire osgiWire : wiresList) {
                final MultiportWireConfiguration wire = toWireConfiguration(osgiWire);
                if (wire == null) {
                    continue;
                }
                if (!newWires.contains(wire) || componentsToDelete.contains(wire.getEmitterPid())
                        || componentsToDelete.contains(wire.getReceiverPid())) {
                    logger.info("Removing wire between {} and {} ...", wire.getEmitterPid(), wire.getReceiverPid());
                    this.wireAdmin.deleteWire(osgiWire);
                    logger.info("Removing wire between {} and {} ... done", wire.getEmitterPid(),
                            wire.getReceiverPid());
                }
            }
        } catch (InvalidSyntaxException e) {
            // no need since no filter is passed to getWires()
        }
    }

    private void deleteAllWires() {

        try {
            final Wire[] wires = this.wireAdmin.getWires(null);

            if (wires == null) {
                return;
            }

            for (Wire w : wires) {
                if (toWireConfiguration(w) != null) {
                    this.wireAdmin.deleteWire(w);
                }
            }
        } catch (InvalidSyntaxException e) {
            // no need since no filter is passed to getWires()
        }

    }

    private ConfigurationRevisionService revisions() throws KuraException {
        if (!(this.configurationService instanceof ConfigurationRevisionService service)) {
            throw new Rejected(Reason.UNSUPPORTED);
        }
        return service;
    }

    @Override
    public synchronized EditingView getForEditing(Set<String> additionalPids) throws KuraException {
        if (this.conditionalOutcomeUncertain) { throw new Rejected(Reason.CONFLICT); }
        if (additionalPids == null || additionalPids.size() > 512 || additionalPids.stream().anyMatch(java.util.Objects::isNull)) {
            throw new Rejected(Reason.INVALID_ARGUMENT);
        }
        ConfigurationRevisionService revisionService = revisions();
        ConfigurationRevisionService.ReadView graphRead = revisionService.readRevisionView(CONF_PID);
        WireGraphConfiguration persisted = loadWireGraphConfiguration(graphRead.configuration().getConfigurationProperties());
        if (persisted == null) { throw new Rejected(Reason.CONFLICT); }
        Set<String> required = new HashSet<>(additionalPids);
        required.add(CONF_PID);
        Set<String> members = new HashSet<>();
        for (WireComponentConfiguration component : persisted.getWireComponentConfigurations()) {
            if (component == null || component.getConfiguration() == null
                    || !members.add(component.getConfiguration().getPid())) { throw new Rejected(Reason.CONFLICT); }
            required.add(component.getConfiguration().getPid());
        }
        Map<String, ConfigurationRevisionService.ReadView> views = revisionService.readRevisionViews(required);
        if (!graphRead.revision().equals(views.get(CONF_PID).revision())) { throw new Rejected(Reason.CONFLICT); }
        List<WireComponentConfiguration> components = new ArrayList<>();
        for (WireComponentConfiguration component : persisted.getWireComponentConfigurations()) {
            components.add(new WireComponentConfiguration(views.get(component.getConfiguration().getPid()).configuration(),
                    new HashMap<>(component.getProperties())));
        }
        return new EditingView(new WireGraphConfiguration(fillRenderingPropertyDefaults(components),
                new ArrayList<>(persisted.getWireConfigurations())), views);
    }

    @Override
    public boolean supportsLayoutUpdate() {
        return this.configurationService instanceof ConfigurationRevisionService;
    }

    private static Set<MultiportWireConfiguration> copyEdges(List<MultiportWireConfiguration> input) throws Rejected {
        Set<MultiportWireConfiguration> edges = new LinkedHashSet<>();
        for (MultiportWireConfiguration edge : input) {
            if (edge == null || !edges.add(new MultiportWireConfiguration(edge.getEmitterPid(), edge.getReceiverPid(),
                    edge.getEmitterPort(), edge.getReceiverPort()))) {
                throw new Rejected(Reason.INVALID_ARGUMENT);
            }
        }
        return edges;
    }

    @Override
    public synchronized void updateLayoutIfUnchanged(String revision, Map<String, Position> moves,
            List<MultiportWireConfiguration> added, List<MultiportWireConfiguration> removed) throws KuraException {
        if (this.conditionalOutcomeUncertain) { throw new Rejected(Reason.CONFLICT); }
        if (revision == null || !revision.matches("[0-9a-f]{64}") || moves == null || moves.size() > 4096
                || added == null || added.size() > 4096 || removed == null || removed.size() > 4096
                || moves.isEmpty() && added.isEmpty() && removed.isEmpty()) {
            throw new Rejected(Reason.INVALID_ARGUMENT);
        }
        Map<String, Position> pending = new HashMap<>(moves);
        Set<MultiportWireConfiguration> additions = copyEdges(added);
        Set<MultiportWireConfiguration> removals = copyEdges(removed);
        if (!Collections.disjoint(additions, removals)) { throw new Rejected(Reason.INVALID_ARGUMENT); }

        // The graph owns member IDs, port counts, positions and edges. Derive every
        // node from its guarded value. No member configuration is read or submitted.
        var read = revisions().readRevisionView(CONF_PID);
        if (!revision.equals(read.revision())) { throw new Rejected(Reason.CONFLICT); }
        var properties = new HashMap<>(read.configuration().getConfigurationProperties());
        WireGraphConfiguration before = loadWireGraphConfiguration(properties);
        List<WireComponentConfiguration> nodes = copyAndValidateGraph(before, 4096);
        for (int i = 0; i < nodes.size(); i++) {
            WireComponentConfiguration node = nodes.get(i);
            String pid = node.getConfiguration().getPid();
            if (pending.containsKey(pid)) {
                Position point = pending.remove(pid);
                if (point == null || !Float.isFinite(point.x()) || !Float.isFinite(point.y())
                        || Math.abs(point.x()) > 1_000_000 || Math.abs(point.y()) > 1_000_000) {
                    throw new Rejected(Reason.INVALID_ARGUMENT);
                }
                var rendering = new HashMap<>(node.getProperties());
                rendering.put("position.x", point.x());
                rendering.put("position.y", point.y());
                nodes.set(i, new WireComponentConfiguration(node.getConfiguration(), rendering));
            }
        }
        Set<MultiportWireConfiguration> edges = new LinkedHashSet<>(before.getWireConfigurations());
        if (!pending.isEmpty() || !edges.containsAll(removals) || !Collections.disjoint(edges, additions)) {
            throw new Rejected(Reason.INVALID_ARGUMENT);
        }
        edges.removeAll(removals);
        edges.addAll(additions);
        if (edges.size() > 4096) { throw new Rejected(Reason.INVALID_ARGUMENT); }
        WireGraphConfiguration result = new WireGraphConfiguration(nodes, new ArrayList<>(edges));
        if (!additions.isEmpty()) {
            validateEdges(result.getWireConfigurations(), nodes.stream().collect(
                    Collectors.toMap(node -> node.getConfiguration().getPid(), node -> node)));
        }
        String json = marshal(result);
        if (json == null) { throw new Rejected(Reason.INVALID_ARGUMENT); }
        properties.put(NEW_WIRE_GRAPH_PROPERTY, json);
        var graph = new ComponentConfigurationImpl(CONF_PID, null, properties);
        submitGraph(result, List.of(graph), List.of(), Set.of(), Map.of(CONF_PID, revision), !removals.isEmpty());
    }

    @Override
    public synchronized void updateIfUnchanged(WireGraphConfiguration newConfiguration,
            List<ComponentConfiguration> additionalConfigurations, Map<String, String> expectedRevisions)
            throws KuraException {
        if (this.conditionalOutcomeUncertain) { throw new Rejected(Reason.CONFLICT); }
        if (newConfiguration == null || additionalConfigurations == null || expectedRevisions == null
                || !expectedRevisions.containsKey(CONF_PID)) { throw new Rejected(Reason.INVALID_ARGUMENT); }
        Map<String, String> guards = new HashMap<>(expectedRevisions);
        EditingView before = getForEditing(guards.keySet());
        for (Map.Entry<String, String> guard : guards.entrySet()) {
            if (guard.getValue() == null || !guard.getValue().matches("[0-9a-f]{64}")) {
                throw new Rejected(Reason.INVALID_ARGUMENT);
            }
            if (!guard.getValue().equals(before.views().get(guard.getKey()).revision())) {
                throw new Rejected(Reason.CONFLICT);
            }
        }
        // A submitted baseline must cover removed members as well as the retained graph.
        if (!guards.keySet().containsAll(before.views().keySet())) { throw new Rejected(Reason.CONFLICT); }
        List<WireComponentConfiguration> components = copyAndValidateGraph(newConfiguration, 511);
        WireGraphConfiguration result = new WireGraphConfiguration(components,
                new ArrayList<>(newConfiguration.getWireConfigurations()));
        List<WireComponentConfiguration> current = before.graph().getWireComponentConfigurations();
        Set<String> removed = getComponentsToDelete(current, components);
        // A brand-new WireAsset is not an existing factory deletion. Existing assets
        // outside the old graph are guarded through the additional paired views.
        removed.removeIf(pid -> !before.views().containsKey(pid));
        Set<String> oldMembers = current.stream().map(c -> c.getConfiguration().getPid()).collect(Collectors.toSet());
        List<ConfigurationRevisionService.Creation> creations = new ArrayList<>();
        List<ComponentConfiguration> updates = new ArrayList<>();
        Set<String> allPids = new HashSet<>();
        for (WireComponentConfiguration component : components) {
            ComponentConfiguration config = component.getConfiguration();
            String pid = config.getPid(); allPids.add(pid);
            if (!oldMembers.contains(pid) && before.views().containsKey(pid)) {
                Object oldFactory = before.views().get(pid).configuration().getConfigurationProperties().get(SERVICE_FACTORYPID);
                Object newFactory = config.getConfigurationProperties() == null ? null : config.getConfigurationProperties().get(SERVICE_FACTORYPID);
                if (!WIRE_ASSET_FACTORY_PID.equals(oldFactory) || !WIRE_ASSET_FACTORY_PID.equals(newFactory)) {
                    throw new Rejected(Reason.CONFLICT);
                }
            }
            if (!oldMembers.contains(pid) || removed.contains(pid)) {
                Map<String, Object> properties = config.getConfigurationProperties() == null ? null
                        : new HashMap<>(config.getConfigurationProperties());
                if (properties == null || !(properties.get(SERVICE_FACTORYPID) instanceof String factory)) {
                    throw new Rejected(Reason.INVALID_ARGUMENT);
                }
                for (String name : Set.of(SERVICE_PID, KURA_SERVICE_PID, "component.id", "component.name", "service.bundleLocation")) {
                    properties.remove(name);
                }
                properties.put(Constants.RECEIVER_PORT_COUNT_PROP_NAME.value(), component.getProperties().get(INPUT_PORT_COUNT));
                properties.put(Constants.EMITTER_PORT_COUNT_PROP_NAME.value(), component.getProperties().get(OUTPUT_PORT_COUNT));
                creations.add(new ConfigurationRevisionService.Creation(factory, pid, properties));
            } else if (config.getConfigurationProperties() != null) {
                updates.add(config);
            }
        }
        for (ComponentConfiguration additional : new ArrayList<>(additionalConfigurations)) {
            if (additional == null || !allPids.add(additional.getPid()) || CONF_PID.equals(additional.getPid())) {
                throw new Rejected(Reason.INVALID_ARGUMENT);
            }
            updates.add(additional);
        }
        String json = marshal(result);
        if (json == null) { throw new Rejected(Reason.INVALID_ARGUMENT); }
        Map<String, Object> graphProperties = new HashMap<>(before.views().get(CONF_PID).configuration().getConfigurationProperties());
        graphProperties.put(NEW_WIRE_GRAPH_PROPERTY, json);
        updates.add(new ComponentConfigurationImpl(CONF_PID, null, graphProperties));
        submitGraph(result, updates, creations, removed, guards, true);
    }

    private void submitGraph(WireGraphConfiguration result, List<ComponentConfiguration> updates,
            List<ConfigurationRevisionService.Creation> creations, Set<String> removed, Map<String, String> guards,
            boolean reconcileRemovals) throws KuraException {
        try {
            revisions().applyConfigurationPlanIfUnchanged(updates, creations, removed, guards);
        } catch (Rejected e) {
            throw e; // The Core contract guarantees that Rejected precedes dispatch.
        } catch (KuraException | RuntimeException e) {
            this.conditionalOutcomeUncertain = true;
            throw new KuraException(KuraErrorCode.CONFIGURATION_UPDATE, e);
        } catch (Error e) {
            this.conditionalOutcomeUncertain = true; throw e;
        }
        try {
            // No tracker/WireAdmin action occurs until all Core baselines were admitted.
            if (reconcileRemovals) {
                deleteWiresAfterAdmission(new HashSet<>(result.getWireConfigurations()), removed);
            }
            this.currentConfiguration = result;
            // Keep the tracker open: an identical graph property can suppress the
            // CM callback even when an asset was recreated. Its component callbacks
            // and the ordinary graph callback create wires after this monitor exits.
            // Submission is not a runtime health acknowledgement.
        } catch (KuraException | RuntimeException e) {
            this.conditionalOutcomeUncertain = true;
            throw new KuraException(KuraErrorCode.CONFIGURATION_UPDATE, e);
        } catch (Error e) {
            this.conditionalOutcomeUncertain = true; throw e;
        }
    }

    private List<WireComponentConfiguration> copyAndValidateGraph(WireGraphConfiguration graph, int limit) throws Rejected {
        if (graph.getWireComponentConfigurations() == null || graph.getWireConfigurations() == null
                || graph.getWireComponentConfigurations().size() > limit) { throw new Rejected(Reason.INVALID_ARGUMENT); }
        Map<String, WireComponentConfiguration> members = new HashMap<>();
        List<WireComponentConfiguration> result = new ArrayList<>();
        for (WireComponentConfiguration component : graph.getWireComponentConfigurations()) {
            if (component == null || component.getConfiguration() == null || component.getProperties() == null) {
                throw new Rejected(Reason.INVALID_ARGUMENT);
            }
            ComponentConfiguration configuration = component.getConfiguration();
            String pid = configuration.getPid();
            if (pid == null || pid.isBlank() || CONF_PID.equals(pid) || members.containsKey(pid)) {
                throw new Rejected(Reason.INVALID_ARGUMENT);
            }
            Map<String, Object> rendering = new HashMap<>(component.getProperties());
            for (String key : List.of(INPUT_PORT_COUNT, OUTPUT_PORT_COUNT)) {
                if (!(rendering.get(key) instanceof Integer count) || count < 0) {
                    throw new Rejected(Reason.INVALID_ARGUMENT);
                }
            }
            for (String key : List.of("position.x", "position.y")) {
                Object value = rendering.get(key);
                if (value != null && (!(value instanceof Number number) || !Double.isFinite(number.doubleValue()))) {
                    throw new Rejected(Reason.INVALID_ARGUMENT);
                }
            }
            ComponentConfiguration copied = new ComponentConfigurationImpl(pid, null,
                    configuration.getConfigurationProperties() == null ? null : new HashMap<>(configuration.getConfigurationProperties()));
            WireComponentConfiguration copy = new WireComponentConfiguration(copied, rendering);
            members.put(pid, copy); result.add(copy);
        }
        validateEdges(graph.getWireConfigurations(), members);
        return fillRenderingPropertyDefaults(result);
    }

    private static void validateEdges(List<MultiportWireConfiguration> configurations,
            Map<String, WireComponentConfiguration> members) throws Rejected {
        Set<MultiportWireConfiguration> edges = new HashSet<>();
        for (MultiportWireConfiguration edge : configurations) {
            if (edge == null || !members.containsKey(edge.getEmitterPid()) || !members.containsKey(edge.getReceiverPid())
                    || edge.getEmitterPort() < 0 || edge.getReceiverPort() < 0
                    || edge.getEmitterPort() >= (Integer) members.get(edge.getEmitterPid()).getProperties().get(OUTPUT_PORT_COUNT)
                    || edge.getReceiverPort() >= (Integer) members.get(edge.getReceiverPid()).getProperties().get(INPUT_PORT_COUNT)
                    || !edges.add(edge)) { throw new Rejected(Reason.INVALID_ARGUMENT); }
        }
    }

    private void deleteWiresAfterAdmission(Set<MultiportWireConfiguration> desired, Set<String> removed) throws KuraException {
        try {
            Wire[] wires = this.wireAdmin.getWires(null);
            if (wires == null) { return; }
            for (Wire wire : wires) {
                MultiportWireConfiguration config = toWireConfiguration(wire);
                if (config != null && (!desired.contains(config) || removed.contains(config.getEmitterPid())
                        || removed.contains(config.getReceiverPid()))) { this.wireAdmin.deleteWire(wire); }
            }
        } catch (InvalidSyntaxException e) { throw new KuraException(KuraErrorCode.CONFIGURATION_UPDATE, e); }
    }

    @Override
    public synchronized void update(WireGraphConfiguration newConfiguration) throws KuraException {

        final WireGraphConfiguration currentGraphConfiguration = get();
        final List<WireComponentConfiguration> currentWireComponents = currentGraphConfiguration
                .getWireComponentConfigurations();

        List<ComponentConfiguration> componentConfigurations = new ArrayList<>();

        List<WireComponentConfiguration> newWireComponentConfigurations = newConfiguration
                .getWireComponentConfigurations();

        validateWireComponentConfigurations(newWireComponentConfigurations);

        newWireComponentConfigurations = fillRenderingPropertyDefaults(newWireComponentConfigurations);

        Set<MultiportWireConfiguration> newWires = new HashSet<>(newConfiguration.getWireConfigurations());

        // Evaluate deletable components
        Set<String> componentsToDeletePids = getComponentsToDelete(currentWireComponents,
                newWireComponentConfigurations);

        List<WireComponentConfiguration> componentsToCreate = getComponentsToCreate(currentWireComponents,
                newWireComponentConfigurations);

        validateComponentsToCreate(componentsToCreate);

        logger.info("Closing Wire Component Service tracker...");
        if (this.wireComponentServiceTracker != null) {
            this.wireComponentServiceTracker.close();
            this.wireComponentServiceTracker = null;
        }
        logger.info("Closing Wire Component Service tracker...done");

        for (final String pid : componentsToDeletePids) {
            this.configurationService.deleteFactoryConfiguration(pid, false);
        }

        deleteNoLongerExistingWires(newWires, componentsToDeletePids);
        // create new components

        List<String> createdPids = new ArrayList<>();
        for (WireComponentConfiguration componentToCreate : componentsToCreate) {

            final ComponentConfiguration configToCreate = componentToCreate.getConfiguration();
            try {
                final Map<String, Object> wireComponentProps = componentToCreate.getProperties();
                final Map<String, Object> configurationProps = configToCreate.getConfigurationProperties();

                String factoryPid = (String) configurationProps.get(SERVICE_FACTORYPID);

                configurationProps.put(Constants.RECEIVER_PORT_COUNT_PROP_NAME.value(),
                        wireComponentProps.get(INPUT_PORT_COUNT));
                configurationProps.put(Constants.EMITTER_PORT_COUNT_PROP_NAME.value(),
                        wireComponentProps.get(OUTPUT_PORT_COUNT));

                this.configurationService.createFactoryConfiguration(factoryPid, configToCreate.getPid(),
                        configurationProps, false);
            } catch (Exception e) {
                deleteConfigurations(createdPids);
                throw e;
            }
            createdPids.add(configToCreate.getPid());
        }

        // Evaluate updatable components
        List<WireComponentConfiguration> componentsToUpdate = getComponentsToUpdate(newWireComponentConfigurations,
                componentsToCreate);
        for (WireComponentConfiguration componentToUpdate : componentsToUpdate) {
            componentConfigurations.add(componentToUpdate.getConfiguration());
        }

        final WireGraphConfiguration resultConfig = new WireGraphConfiguration(newWireComponentConfigurations,
                newConfiguration.getWireConfigurations());

        String jsonConfig = marshal(resultConfig);
        ComponentConfiguration wireGraphServiceComponentConfig = this.configurationService
                .getComponentConfiguration(CONF_PID);
        wireGraphServiceComponentConfig.getConfigurationProperties().put(NEW_WIRE_GRAPH_PROPERTY, jsonConfig);

        componentConfigurations.add(wireGraphServiceComponentConfig);

        this.currentConfiguration = resultConfig;
        this.configurationService.updateConfigurations(componentConfigurations, true);
        this.conditionalOutcomeUncertain = false;
    }

    private void validateComponentsToCreate(final List<WireComponentConfiguration> componentsToCreate)
            throws KuraException {
        for (WireComponentConfiguration componentToCreate : componentsToCreate) {

            final ComponentConfiguration configToCreate = componentToCreate.getConfiguration();
            final Map<String, Object> wireComponentProps = componentToCreate.getProperties();
            final Map<String, Object> configurationProps = configToCreate.getConfigurationProperties();

            if (configurationProps == null) {
                throw new KuraException(KuraErrorCode.BAD_REQUEST, null,
                        configurationPropertiesMissingMessage(componentToCreate));
            }

            if (!(configurationProps.get(SERVICE_FACTORYPID) instanceof String)) {
                throw new KuraException(KuraErrorCode.BAD_REQUEST, null,
                        propertyMissingMessage(componentToCreate, SERVICE_FACTORYPID));
            }

            if (!(wireComponentProps.get(INPUT_PORT_COUNT) instanceof Integer)) {
                throw new KuraException(KuraErrorCode.BAD_REQUEST, null,
                        propertyMissingMessage(componentToCreate, INPUT_PORT_COUNT));
            }

            if (!(wireComponentProps.get(OUTPUT_PORT_COUNT) instanceof Integer)) {
                throw new KuraException(KuraErrorCode.BAD_REQUEST, null,
                        propertyMissingMessage(componentToCreate, OUTPUT_PORT_COUNT));
            }
        }
    }

    private void validateWireComponentConfigurations(final List<WireComponentConfiguration> componentsToCreate)
            throws KuraException {
        for (WireComponentConfiguration componentToCreate : componentsToCreate) {

            final Map<String, Object> wireComponentProps = componentToCreate.getProperties();

            if (!(wireComponentProps.get(INPUT_PORT_COUNT) instanceof Integer)) {
                throw new KuraException(KuraErrorCode.BAD_REQUEST, null,
                        propertyMissingMessage(componentToCreate, INPUT_PORT_COUNT));
            }

            if (!(wireComponentProps.get(OUTPUT_PORT_COUNT) instanceof Integer)) {
                throw new KuraException(KuraErrorCode.BAD_REQUEST, null,
                        propertyMissingMessage(componentToCreate, OUTPUT_PORT_COUNT));
            }
        }
    }

    private String propertyMissingMessage(WireComponentConfiguration componentToCreate, final String property) {
        return "Component " + componentToCreate.getConfiguration().getPid() + " must be created but the \"" + property
                + "\" property is not valid";
    }

    private String configurationPropertiesMissingMessage(WireComponentConfiguration componentToCreate) {
        return "Component " + componentToCreate.getConfiguration().getPid()
                + " must be created but configuration properties are not specified";
    }

    private void deleteConfigurations(List<String> createdPids) {
        for (String createdPid : createdPids) {
            try {
                this.configurationService.deleteFactoryConfiguration(createdPid, false);
            } catch (Exception e1) {
                logger.debug("Failed to delete factory configuration", e1);
            }
        }
    }

    private List<WireComponentConfiguration> getComponentsToUpdate(
            List<WireComponentConfiguration> newWireComponentConfigurations,
            List<WireComponentConfiguration> newComponents) {
        List<WireComponentConfiguration> componentsToUpdate = new ArrayList<>();

        for (WireComponentConfiguration newWireComponentConfiguration : newWireComponentConfigurations) {
            if (newWireComponentConfiguration.getConfiguration().getConfigurationProperties() != null) {
                componentsToUpdate.add(newWireComponentConfiguration);
            }
        }

        componentsToUpdate.removeAll(newComponents);
        return componentsToUpdate;
    }

    private List<WireComponentConfiguration> getComponentsToCreate(
            List<WireComponentConfiguration> oldWireComponentConfigurations,
            List<WireComponentConfiguration> newWireComponentConfigurations) {

        Set<String> oldPids = oldWireComponentConfigurations.stream().map(com -> com.getConfiguration().getPid())
                .collect(Collectors.toSet());

        return newWireComponentConfigurations.stream().filter(newCom -> {
            final Optional<String> factoryPid = getFactoryPid(newCom);

            final boolean isNewComponent = !oldPids.contains(newCom.getConfiguration().getPid());
            final boolean isWireAsset = factoryPid.isPresent()
                    && WIRE_ASSET_FACTORY_PID.contentEquals(factoryPid.get());

            return isNewComponent || isWireAsset;
        }).collect(Collectors.toList());

    }

    private Set<String> getComponentsToDelete(List<WireComponentConfiguration> oldWireComponentConfigurations,
            List<WireComponentConfiguration> newWireComponentConfigurations) {

        final Map<String, WireComponentConfiguration> newGrouped = newWireComponentConfigurations.stream()
                .collect(Collectors.toMap(c -> c.getConfiguration().getPid(), c -> c));

        return Stream.concat(//
                oldWireComponentConfigurations.stream().filter(comp -> {
                    final ComponentConfiguration config = comp.getConfiguration();

                    final String pid = config.getPid();

                    final Optional<String> oldFactoryPid = getFactoryPid(comp);
                    final Optional<String> newFactoryPid = Optional.ofNullable(newGrouped.get(pid))
                            .flatMap(WireGraphServiceImpl::getFactoryPid);

                    final boolean hasBeenRemoved = !newGrouped.containsKey(pid);
                    final boolean isWireAsset = oldFactoryPid.isPresent()
                            && WIRE_ASSET_FACTORY_PID.equals(oldFactoryPid.get());
                    final boolean hasChangedFactoryPid = newFactoryPid.isPresent() && oldFactoryPid.isPresent()
                            && !oldFactoryPid.get().contentEquals(newFactoryPid.get());

                    return hasChangedFactoryPid || hasBeenRemoved && !isWireAsset;
                }), //
                newWireComponentConfigurations.stream().filter(WireGraphServiceImpl::isWireAsset)//
        ).map(c -> c.getConfiguration().getPid()).collect(Collectors.toSet());

    }

    @Override
    public synchronized void delete() throws KuraException {
        deleteAllWires();

        for (WireComponentConfiguration config : this.currentConfiguration.getWireComponentConfigurations()) {
            this.configurationService.deleteFactoryConfiguration(config.getConfiguration().getPid(), false);
        }

        WireGraphConfiguration newWireGraphConfiguration = new WireGraphConfiguration(new ArrayList<>(),
                new ArrayList<>());

        String jsonConfig = marshal(newWireGraphConfiguration);
        ComponentConfiguration wireGraphServiceComponentConfig = this.configurationService
                .getComponentConfiguration(CONF_PID);
        wireGraphServiceComponentConfig.getConfigurationProperties().put(NEW_WIRE_GRAPH_PROPERTY, jsonConfig);

        this.configurationService.updateConfiguration(CONF_PID,
                wireGraphServiceComponentConfig.getConfigurationProperties(), true);
        this.currentConfiguration = newWireGraphConfiguration;
        this.conditionalOutcomeUncertain = false;
    }

    @Override
    public WireGraphConfiguration get() throws KuraException {

        List<ComponentConfiguration> configServiceComponentConfigurations = this.configurationService
                .getComponentConfigurations(WIRE_COMPONENT_FILTER);

        WireGraphConfiguration wireGraphConfiguration = this.currentConfiguration;

        List<WireComponentConfiguration> wireComponentConfigurations = wireGraphConfiguration
                .getWireComponentConfigurations();

        List<WireComponentConfiguration> completeWireComponentConfigurations = new ArrayList<>();
        for (WireComponentConfiguration wireComponentConfiguration : wireComponentConfigurations) {
            ComponentConfiguration wComponentConfiguration = wireComponentConfiguration.getConfiguration();
            Map<String, Object> wComponentProperties = wireComponentConfiguration.getProperties();
            String wComponentPid = wComponentConfiguration.getPid();

            for (ComponentConfiguration configServiceComponentConfiguration : configServiceComponentConfigurations) {
                if (wComponentPid.equals(configServiceComponentConfiguration.getPid())) {
                    wComponentConfiguration = new ComponentConfigurationImpl(wComponentPid,
                            (Tocd) configServiceComponentConfiguration.getDefinition(),
                            configServiceComponentConfiguration.getConfigurationProperties());
                    break;
                }
            }
            completeWireComponentConfigurations
                    .add(new WireComponentConfiguration(wComponentConfiguration, wComponentProperties));
        }

        return new WireGraphConfiguration(completeWireComponentConfigurations,
                wireGraphConfiguration.getWireConfigurations());
    }

    private ServiceReference<Marshaller>[] getJsonMarshallers() {
        return ServiceUtil.getServiceReferences(this.bundleContext, Marshaller.class,
                "(kura.service.pid=org.eclipse.kura.json.marshaller.unmarshaller.provider)");
    }

    private ServiceReference<Unmarshaller>[] getJsonUnmarshallers() {
        return ServiceUtil.getServiceReferences(this.bundleContext, Unmarshaller.class,
                "(kura.service.pid=org.eclipse.kura.json.marshaller.unmarshaller.provider)");
    }

    protected <T> T unmarshal(String string, Class<T> clazz) throws KuraException {
        T result = null;
        final ServiceReference<Unmarshaller>[] unmarshallerSRs = getJsonUnmarshallers();
        try {
            for (final ServiceReference<Unmarshaller> unmarshallerSR : unmarshallerSRs) {
                final Unmarshaller unmarshaller = this.bundleContext.getService(unmarshallerSR);
                try {
                    result = unmarshaller.unmarshal(string, clazz);
                    if (result != null) {
                        break;
                    }
                } finally {
                    this.bundleContext.ungetService(unmarshallerSR);
                }
            }
        } catch (Exception e) {
            logger.warn("Failed to extract persisted configuration.", e);
        }
        if (result == null) {
            throw new KuraException(KuraErrorCode.DECODER_ERROR, "configuration");
        }
        return result;
    }

    protected String marshal(Object object) {
        String result = null;
        final ServiceReference<Marshaller>[] marshallerSRs = getJsonMarshallers();
        try {
            for (final ServiceReference<Marshaller> marshallerSR : marshallerSRs) {
                final Marshaller marshaller = this.bundleContext.getService(marshallerSR);
                try {
                    result = marshaller.marshal(object);
                    if (result != null) {
                        break;
                    }
                } finally {
                    this.bundleContext.ungetService(marshallerSR);
                }
            }
        } catch (Exception e) {
            logger.warn("Failed to marshal configuration.", e);
        }
        return result;
    }

    private String getServicePidByKuraServicePid(
            Collection<ServiceReference<WireComponent>> wireComponentServiceReferences, String kuraServicePid) {
        return wireComponentServiceReferences.stream()
                .filter(ref -> kuraServicePid.equals(ref.getProperty(KURA_SERVICE_PID)))
                .map(ref -> (String) ref.getProperty(SERVICE_PID)).findAny().orElse(null);
    }

    protected String getServicePidByKuraServicePid(String kuraServicePid) {
        try {
            return getServicePidByKuraServicePid(this.bundleContext.getServiceReferences(WireComponent.class, null),
                    kuraServicePid);
        } catch (InvalidSyntaxException e) {
            return null;
        }
    }

    private WireGraphConfiguration loadWireGraphConfiguration(Map<String, Object> properties) throws KuraException {
        String jsonWireGraph = (String) properties.get(NEW_WIRE_GRAPH_PROPERTY);
        return unmarshal(jsonWireGraph, WireGraphConfiguration.class);
    }

    private static boolean isWireAsset(final WireComponentConfiguration config) {
        final Optional<String> factoryPid = getFactoryPid(config);

        return factoryPid.isPresent() && WIRE_ASSET_FACTORY_PID.contentEquals(factoryPid.get());
    }

    private static Map<String, Object> buildDefaultRenderingProperties() {
        final Map<String, Object> result = new HashMap<>(2);

        result.put("position.x", 0.0f);
        result.put("position.y", 0.0f);

        return Collections.unmodifiableMap(result);
    }

    private static List<WireComponentConfiguration> fillRenderingPropertyDefaults(
            List<WireComponentConfiguration> newWireComponentConfigurations) {

        return newWireComponentConfigurations.stream().map(config -> {
            final Optional<Map<String, Object>> originalRenderingProperties = Optional
                    .ofNullable(config.getProperties());

            final Map<String, Object> result = new HashMap<>(DEFAULT_RENDERING_PROPERTIES);

            if (originalRenderingProperties.isPresent()) {
                result.putAll(originalRenderingProperties.get());
            }

            return new WireComponentConfiguration(config.getConfiguration(), result);
        }).collect(Collectors.toList());
    }

    private static Optional<String> getFactoryPid(final WireComponentConfiguration config) {
        final ComponentConfiguration compConfig = config.getConfiguration();

        if (compConfig == null) {
            return Optional.empty();
        }

        final Map<String, Object> properties = compConfig.getConfigurationProperties();

        if (properties == null) {
            return Optional.empty();
        }

        final Object rawFactoryPid = properties.get(SERVICE_FACTORYPID);

        if (!(rawFactoryPid instanceof String)) {
            return Optional.empty();
        }

        return Optional.of((String) rawFactoryPid);
    }

    private static Filter getWireComponentConfigurationFilter() {
        try {
            return FrameworkUtil.createFilter(
                    "(|(objectClass=org.eclipse.kura.wire.WireComponent)(objectClass=org.eclipse.kura.wire.WireEmitter)"
                            + "(objectClass=org.eclipse.kura.wire.WireReceiver))");
        } catch (final Exception e) {
            logger.warn("failed to init wire component configuration filter", e);
            return null;
        }
    }

}
