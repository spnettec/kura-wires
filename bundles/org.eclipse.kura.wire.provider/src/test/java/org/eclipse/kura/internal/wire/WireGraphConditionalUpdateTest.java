/*******************************************************************************
 * Copyright (c) 2026 Contributors to the Eclipse Foundation
 * SPDX-License-Identifier: EPL-2.0
 ******************************************************************************/
package org.eclipse.kura.internal.wire;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.*;
import java.util.concurrent.*;
import org.eclipse.kura.KuraErrorCode;
import org.eclipse.kura.KuraException;
import org.eclipse.kura.configuration.*;
import org.eclipse.kura.configuration.ConfigurationRevisionService.*;
import org.eclipse.kura.core.configuration.ComponentConfigurationImpl;
import org.eclipse.kura.core.testutil.TestUtil;
import org.eclipse.kura.internal.json.marshaller.unmarshaller.JsonMarshallUnmarshallImpl;
import org.eclipse.kura.wire.graph.*;
import org.junit.jupiter.api.Test;
import org.osgi.framework.InvalidSyntaxException;
import org.osgi.service.wireadmin.WireAdmin;
import org.osgi.util.tracker.ServiceTracker;

class WireGraphConditionalUpdateTest {
    static final String GRAPH="org.eclipse.kura.wire.graph.WireGraphService";
    static final String ASSET="org.eclipse.kura.wire.WireAsset";
    static final JsonMarshallUnmarshallImpl JSON=new JsonMarshallUnmarshallImpl();
    static ComponentConfiguration config(String pid,String factory) {
        return new ComponentConfigurationImpl(pid,null,new HashMap<>(Map.of("service.factoryPid",factory,"name",pid)));
    }
    static WireComponentConfiguration component(String pid,String factory,int inputs,int outputs) {
        return new WireComponentConfiguration(config(pid,factory),new HashMap<>(Map.of(
                "inputPortCount",inputs,"outputPortCount",outputs,"position.x",0f,"position.y",0f)));
    }
    static WireGraphConfiguration empty() {return new WireGraphConfiguration(List.of(),List.of());}
    static WireGraphConfiguration graph() {
        return new WireGraphConfiguration(List.of(component("emitter","emitter.factory",0,1),component("receiver","receiver.factory",1,0)),
                List.of(new MultiportWireConfiguration("emitter","receiver",0,0)));
    }
    static class Fixture {
        final ConfigurationService cs=mock(ConfigurationService.class,withSettings().extraInterfaces(ConfigurationRevisionService.class));
        final ConfigurationRevisionService revisions=(ConfigurationRevisionService)cs;
        final WireAdmin admin=mock(WireAdmin.class);
        final Map<String,ComponentConfiguration> values=new HashMap<>();
        final Map<String,Integer> versions=new HashMap<>();
        final WireGraphServiceImpl service=new WireGraphServiceImpl() {
            @Override protected <T>T unmarshal(String value,Class<T> type)throws KuraException{return JSON.unmarshal(value,type);}
            @Override protected String marshal(Object value) {try{return JSON.marshal(value);}catch(Exception e){throw new AssertionError(e);}}
        };
        List<ComponentConfiguration> updates;List<Creation> creations;Set<String> deletions;Map<String,String> guards;
        int plans;boolean coreReject,coreUnknown,changeBetweenReads;
        Fixture()throws Exception {
            service.setConfigurationService(cs);service.bindWireAdmin(admin);
            values.put("emitter",config("emitter","emitter.factory"));values.put("receiver",config("receiver","receiver.factory"));
            values.put("driver",config("driver","driver.factory"));setGraph(graph());
            when(revisions.readRevisionView(anyString())).thenAnswer(i->read(i.getArgument(0)));
            when(revisions.readRevisionViews(anySet())).thenAnswer(i->{
                if(changeBetweenReads){changeBetweenReads=false;setGraph(empty());}
                Map<String,ReadView> result=new HashMap<>();
                for(String pid:(Set<String>)i.getArgument(0))result.put(pid,read(pid));return result;
            });
            doAnswer(i->{
                plans++;if(coreReject)throw new Rejected(Reason.CONFLICT);
                if(coreUnknown)throw new KuraException(KuraErrorCode.CONFIGURATION_UPDATE);
                updates=new ArrayList<>(i.getArgument(0));creations=new ArrayList<>(i.getArgument(1));
                deletions=new HashSet<>(i.getArgument(2));guards=new HashMap<>(i.getArgument(3));
                for(var guard:guards.entrySet())if(!guard.getValue().equals(token(guard.getKey())))throw new Rejected(Reason.CONFLICT);
                for(String pid:guards.keySet())versions.merge(pid,1,Integer::sum);
                for(String pid:deletions)values.remove(pid);
                for(Creation creation:creations)values.put(creation.pid(),new ComponentConfigurationImpl(creation.pid(),null,creation.properties()));
                for(ComponentConfiguration update:updates)values.get(update.getPid()).getConfigurationProperties().putAll(update.getConfigurationProperties());
                return null;
            }).when(revisions).applyConfigurationPlanIfUnchanged(anyList(),anyList(),anySet(),anyMap());
        }
        void setGraph(WireGraphConfiguration graph)throws Exception {
            values.put(GRAPH,new ComponentConfigurationImpl(GRAPH,null,new HashMap<>(Map.of("WireGraph",JSON.marshal(graph)))));
            versions.merge(GRAPH,1,Integer::sum);
        }
        String token(String pid){return String.format("%064x",versions.getOrDefault(pid,1));}
        ReadView read(String pid)throws KuraException {
            if(!values.containsKey(pid))throw new Rejected(Reason.NOT_FOUND);
            return new Read(new ComponentConfigurationImpl(pid,null,new HashMap<>(values.get(pid).getConfigurationProperties())),token(pid));
        }
        Map<String,String> baseline()throws KuraException {
            Map<String,String> result=new HashMap<>();service.getForEditing(Set.of("driver")).views().forEach((pid,view)->result.put(pid,view.revision()));return result;
        }
        void assertNoLegacyWrites()throws Exception {
            verify(cs,never()).updateConfigurations(anyList(),anyBoolean());
            verify(cs,never()).createFactoryConfiguration(anyString(),anyString(),anyMap(),anyBoolean());
            verify(cs,never()).deleteFactoryConfiguration(anyString(),anyBoolean());
        }
    }
    @Test void editingReadsPersistedTopologyWithPairedValuesRatherThanOldDsTopology()throws Exception {
        var f=new Fixture();TestUtil.setFieldValue(f.service,"currentConfiguration",empty());
        var view=f.service.getForEditing(Set.of("driver"));assertEquals(2,view.graph().getWireComponentConfigurations().size());
        assertEquals(Set.of(GRAPH,"emitter","receiver","driver"),view.views().keySet());
        assertEquals(f.token(GRAPH),view.views().get(GRAPH).revision());assertEquals(0,f.plans);
    }
    @Test void aGraphChangeWhileGatheringComponentPidsDoesNotMintAnInconsistentView()throws Exception {
        var f=new Fixture();f.changeBetweenReads=true;
        assertEquals(Reason.CONFLICT,assertThrows(Rejected.class,()->f.service.getForEditing(Set.of())).getReason());
        assertEquals(0,f.plans);verifyNoInteractions(f.admin);
    }
    @Test void staleRemovedMembersRejectBeforeCoreOrWireAdminDispatch()throws Exception {
        var f=new Fixture();var before=f.baseline();f.versions.put("emitter",2);
        assertEquals(Reason.CONFLICT,assertThrows(Rejected.class,()->f.service.updateIfUnchanged(empty(),List.of(),before)).getReason());
        assertEquals(0,f.plans);verifyNoInteractions(f.admin);f.assertNoLegacyWrites();
    }
    @Test void staleTopologyAndMissingBaselinesCannotFallBackToLegacyUpdate()throws Exception {
        var f=new Fixture();var before=f.baseline();f.setGraph(empty());
        assertEquals(Reason.CONFLICT,assertThrows(Rejected.class,()->f.service.updateIfUnchanged(graph(),List.of(),before)).getReason());
        assertThrows(Rejected.class,()->f.service.updateIfUnchanged(graph(),List.of(),Map.of()));
        assertEquals(0,f.plans);verifyNoInteractions(f.admin);f.assertNoLegacyWrites();
    }
    @Test void topologyPropertiesDriversAndDeletionsAreSubmittedInOneTypedPlan()throws Exception {
        var f=new Fixture();var before=f.baseline();
        var next=new WireGraphConfiguration(List.of(component("new.emitter","emitter.factory",0,1),component("receiver","receiver.factory",1,0)),
                List.of(new MultiportWireConfiguration("new.emitter","receiver",0,0)));
        f.service.updateIfUnchanged(next,List.of(config("driver","driver.factory")),before);
        assertEquals(1,f.plans);assertEquals(Set.of("emitter"),f.deletions);assertEquals(1,f.creations.size());
        assertEquals("new.emitter",f.creations.get(0).pid());assertEquals(1,f.creations.get(0).properties().get("emitter.port.count"));
        assertEquals(Set.of("receiver","driver",GRAPH),f.updates.stream().map(ComponentConfiguration::getPid).collect(java.util.stream.Collectors.toSet()));
        assertEquals(before,f.guards);f.assertNoLegacyWrites();
    }
    @Test void factoryReplacementIsADeleteAndCreationRatherThanAnUpdateOfTheDeletedInstance()throws Exception {
        var f=new Fixture();var before=f.baseline();
        f.service.updateIfUnchanged(new WireGraphConfiguration(List.of(component("emitter","new.factory",0,1),component("receiver","receiver.factory",1,0)),graph().getWireConfigurations()),List.of(),before);
        assertEquals(Set.of("emitter"),f.deletions);assertEquals("new.factory",f.creations.get(0).factoryPid());
        assertFalse(f.updates.stream().anyMatch(c->"emitter".equals(c.getPid())));
    }
    @Test void aNewAssetHasNoInventedOldDeletionAndAnExistingExternalAssetIsRecreated()throws Exception {
        var f=new Fixture();f.setGraph(empty());var before=f.baseline();
        f.service.updateIfUnchanged(new WireGraphConfiguration(List.of(component("new.asset",ASSET,1,1)),List.of()),List.of(),before);
        assertTrue(f.deletions.isEmpty());assertEquals("new.asset",f.creations.get(0).pid());
        var existing=new Fixture();existing.setGraph(empty());existing.values.put("external.asset",config("external.asset",ASSET));
        var baseline=new HashMap<String,String>();existing.service.getForEditing(Set.of("external.asset")).views().forEach((pid,view)->baseline.put(pid,view.revision()));
        existing.service.updateIfUnchanged(new WireGraphConfiguration(List.of(component("external.asset",ASSET,1,1)),List.of()),List.of(),baseline);
        assertEquals(Set.of("external.asset"),existing.deletions);assertEquals("external.asset",existing.creations.get(0).pid());
    }
    @Test void adoptingAnAssetCannotDeleteAnUnrelatedExistingFactoryPid()throws Exception {
        var f=new Fixture();f.setGraph(empty());f.values.put("unrelated",config("unrelated","cloud.factory"));
        var before=new HashMap<String,String>();f.service.getForEditing(Set.of("unrelated")).views().forEach((pid,view)->before.put(pid,view.revision()));
        var replacement=new WireGraphConfiguration(List.of(component("unrelated",ASSET,1,1)),List.of());
        assertThrows(Rejected.class,()->f.service.updateIfUnchanged(replacement,List.of(),before));
        assertEquals(0,f.plans);verifyNoInteractions(f.admin);f.assertNoLegacyWrites();
    }
    @Test void deletingTheWholeGraphStillIncludesTheGraphConfigurationAndAllRemovedBaselines()throws Exception {
        var f=new Fixture();var before=f.baseline();f.service.updateIfUnchanged(empty(),List.of(),before);
        assertEquals(Set.of("emitter","receiver"),f.deletions);assertEquals(List.of(GRAPH),f.updates.stream().map(ComponentConfiguration::getPid).toList());
        assertEquals("{\"components\":[],\"wires\":[]}",f.updates.get(0).getConfigurationProperties().get("WireGraph"));
    }
    @Test void malformedPortsDuplicateNodesAndUnknownEndpointsRejectBeforeDispatch()throws Exception {
        for(int example=0;example<3;example++) {
            var f=new Fixture();var before=f.baseline();final int n=example;
            var next=n==0?new WireGraphConfiguration(graph().getWireComponentConfigurations(),List.of(new MultiportWireConfiguration("emitter","receiver",1,0))):
                    n==1?new WireGraphConfiguration(List.of(component("same","factory",1,1),component("same","factory",1,1)),List.of()):
                    new WireGraphConfiguration(graph().getWireComponentConfigurations(),List.of(new MultiportWireConfiguration("missing","receiver",0,0)));
            assertEquals(Reason.INVALID_ARGUMENT,assertThrows(Rejected.class,()->f.service.updateIfUnchanged(next,List.of(),before)).getReason());
            assertEquals(0,f.plans);verifyNoInteractions(f.admin);
        }
    }
    @Test void corePrewriteRejectionHasNoWireAdminSideEffectsAndDoesNotPoisonTheView()throws Exception {
        var f=new Fixture();var before=f.baseline();f.coreReject=true;
        assertThrows(Rejected.class,()->f.service.updateIfUnchanged(graph(),List.of(),before));verifyNoInteractions(f.admin);
        assertNotNull(f.service.getForEditing(Set.of()));assertEquals(1,f.plans);
    }
    @Test void coreUnknownFailureBlocksFreshViewsAndHasNoCompensatingReplay()throws Exception {
        var f=new Fixture();var before=f.baseline();f.coreUnknown=true;
        assertFalse(assertThrows(KuraException.class,()->f.service.updateIfUnchanged(graph(),List.of(),before)) instanceof Rejected);
        assertEquals(Reason.CONFLICT,assertThrows(Rejected.class,()->f.service.getForEditing(Set.of())).getReason());
        assertThrows(Rejected.class,()->f.service.updateIfUnchanged(graph(),List.of(),before));assertEquals(1,f.plans);
        verifyNoInteractions(f.admin);f.assertNoLegacyWrites();
    }
    @Test void postAdmissionWireAdminFailureIsUnknownAndBlocksFreshEditableViews()throws Exception {
        var f=new Fixture();var before=f.baseline();when(f.admin.getWires(null)).thenThrow(new InvalidSyntaxException("failure","filter"));
        assertFalse(assertThrows(KuraException.class,()->f.service.updateIfUnchanged(graph(),List.of(),before)) instanceof Rejected);
        assertEquals(1,f.plans);assertThrows(Rejected.class,()->f.service.getForEditing(Set.of()));
    }
    @Test void anIdenticalGraphKeepsItsTrackerOpenAndCannotReplayTheSameBaseline()throws Exception {
        var f=new Fixture();var tracker=mock(ServiceTracker.class);TestUtil.setFieldValue(f.service,"wireComponentServiceTracker",tracker);
        var before=f.baseline();f.service.updateIfUnchanged(graph(),List.of(),before);verify(tracker,never()).close();
        assertEquals(Reason.CONFLICT,assertThrows(Rejected.class,()->f.service.updateIfUnchanged(graph(),List.of(),before)).getReason());assertEquals(1,f.plans);
    }
    @Test void twoEditorsCannotSubmitTheSameGraphBaseline()throws Exception {
        var f=new Fixture();var before=f.baseline();var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            Callable<Boolean> write=()->{start.await();try{f.service.updateIfUnchanged(graph(),List.of(),before);return true;}
                catch(Rejected e){assertEquals(Reason.CONFLICT,e.getReason());return false;}};
            var a=pool.submit(write);var b=pool.submit(write);start.countDown();assertNotEquals(a.get(5,TimeUnit.SECONDS),b.get(5,TimeUnit.SECONDS));
        }
        assertEquals(1,f.plans);
    }

    @Test void thousandMemberLayoutOnlyDispatchesOneGuardedPid() throws Exception {
        var f = new Fixture();
        List<WireComponentConfiguration> nodes = new ArrayList<>();
        List<MultiportWireConfiguration> links = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            nodes.add(component("asset" + i, ASSET, 1, 1));
            if (i % 4 != 0) links.add(new MultiportWireConfiguration("asset" + (i-1), "asset" + i, 0, 0));
        }
        f.setGraph(new WireGraphConfiguration(nodes, links));
        String base = f.token(GRAPH);
        var move = Map.of("asset999", new WireGraphService.Position(308, -4));
        f.service.updateLayoutIfUnchanged(base, move, List.of(), List.of());
        verifyNoInteractions(f.admin);
        verify(f.revisions, never()).readRevisionViews(anySet());
        assertEquals(Map.of(GRAPH, base), f.guards);
        assertEquals(1, f.updates.size());
        assertTrue(f.creations.isEmpty() && f.deletions.isEmpty());
        assertEquals(GRAPH, f.updates.get(0).getPid());
        var result = JSON.unmarshal((String) f.updates.get(0).getConfigurationProperties().get("WireGraph"),
                WireGraphConfiguration.class);
        assertEquals(1000, result.getWireComponentConfigurations().size());
        assertEquals(308f, result.getWireComponentConfigurations().get(999).getProperties().get("position.x"));
        assertEquals(links, result.getWireConfigurations());
        assertEquals(Reason.CONFLICT, assertThrows(Rejected.class,
                () -> f.service.updateLayoutIfUnchanged(base, move, List.of(), List.of())).getReason());
        assertEquals(1, f.plans);
        f.assertNoLegacyWrites();
    }

    @Test void edgesAndMovesAreCheckedAgainstPersistedMembersBeforeDispatch() throws Exception {
        var f = new Fixture();
        String base = f.token(GRAPH);
        var link = graph().getWireConfigurations().get(0);
        for (var edge : List.of(link, new MultiportWireConfiguration("emitter","receiver",1,0),
                new MultiportWireConfiguration("other","receiver",0,0))) {
            assertThrows(Rejected.class, () -> f.service.updateLayoutIfUnchanged(base, Map.of(), List.of(edge), List.of()));
        }
        assertThrows(Rejected.class, () -> f.service.updateLayoutIfUnchanged(base,
                Map.of("missing",new WireGraphService.Position(0,1)), List.of(), List.of()));
        assertThrows(Rejected.class, () -> f.service.updateLayoutIfUnchanged(base,
                Map.of("receiver",new WireGraphService.Position(Float.NaN,1)), List.of(), List.of()));
        assertThrows(Rejected.class, () -> f.service.updateLayoutIfUnchanged(base, Map.of(), List.of(), List.of(link,link)));
        assertEquals(0, f.plans);
        verifyNoInteractions(f.admin);
        f.service.updateLayoutIfUnchanged(base, Map.of(), List.of(), List.of(link));
        verify(f.admin).getWires(null);
        f.service.updateLayoutIfUnchanged(f.token(GRAPH), Map.of(), List.of(link), List.of());
        assertEquals(2, f.plans);
        f.assertNoLegacyWrites();
    }

    @Test void graphOnlyWriteRespectsFinalCasAndUncertainSubmissions() throws Exception {
        var f = new Fixture();
        var remove = graph().getWireConfigurations();
        f.coreReject = true;
        assertThrows(Rejected.class, () -> f.service.updateLayoutIfUnchanged(f.token(GRAPH), Map.of(), List.of(), remove));
        f.coreReject = false;
        f.coreUnknown = true;
        assertFalse(assertThrows(KuraException.class,
                () -> f.service.updateLayoutIfUnchanged(f.token(GRAPH), Map.of(), List.of(), remove)) instanceof Rejected);
        assertThrows(Rejected.class, () -> f.service.updateLayoutIfUnchanged(f.token(GRAPH), Map.of(), List.of(), remove));
        assertEquals(2, f.plans);
        verifyNoInteractions(f.admin);
    }
}
