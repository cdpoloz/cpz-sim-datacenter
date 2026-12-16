package com.cpz.sim.datacenter.config;

import com.cpz.sim.datacenter.config.definition.DatacenterSiteDefinition;

import java.nio.file.Path;

/**
 * Loads a site of one or more rooms from a configuration source.
 *
 * <p>This interface is independent of {@link DatacenterConfigLoader}, which
 * keeps loading exactly one room. An implementation may provide both: the
 * single-room method stays the entry point for a traditional consumer, and this
 * one is what a multi-room consumer calls.
 *
 * @author CPZ
 */
public interface DatacenterSiteConfigLoader {

    /**
     * Loads a site from a configuration file.
     *
     * @param path configuration file to read
     * @return the site declared by that file
     *
     * @throws DatacenterConfigException if the file cannot be read or its
     *         content is not a valid site configuration
     */
    DatacenterSiteDefinition loadSite(Path path);

}
