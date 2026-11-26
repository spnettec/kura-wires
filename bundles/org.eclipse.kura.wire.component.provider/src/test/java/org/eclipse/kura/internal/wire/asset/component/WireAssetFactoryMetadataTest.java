package org.eclipse.kura.internal.wire.asset.component;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;

class WireAssetFactoryMetadataTest {
    @Test void factoryDesignationTargetsTheDeclaredDsComponentAndItsOwnOcd() throws Exception {
        var factory=DocumentBuilderFactory.newInstance();factory.setNamespaceAware(true);
        var ds=factory.newDocumentBuilder().parse(Path.of("OSGI-INF/WireAssetComponent.xml").toFile());
        var metadata=factory.newDocumentBuilder().parse(Path.of("OSGI-INF/metatype/org.eclipse.kura.wire.WireAsset.xml").toFile());
        String pid=ds.getDocumentElement().getAttribute("name");
        assertEquals("org.eclipse.kura.wire.WireAsset",pid);
        var designation=(org.w3c.dom.Element)metadata.getElementsByTagName("Designate").item(0);
        var ocd=(org.w3c.dom.Element)metadata.getElementsByTagName("OCD").item(0);
        var object=(org.w3c.dom.Element)designation.getElementsByTagName("Object").item(0);
        assertEquals(pid,designation.getAttribute("factoryPid"));
        assertEquals(pid,designation.getAttribute("pid"));
        assertEquals(pid,ocd.getAttribute("id"));
        assertEquals(ocd.getAttribute("id"),object.getAttribute("ocdref"));
    }
}
