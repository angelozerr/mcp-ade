/*******************************************************************************
 * Copyright (c) 2026 IBM Corporation and others.
 *
 * This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License 2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *     Angelo ZERR - initial API and implementation
 *******************************************************************************/
package org.eclipse.mcp.ade.admin;

import com.google.gson.JsonParser;
import org.eclipse.mcp.ade.configuration.ApplicationConfiguration;
import org.eclipse.mcp.ade.security.SecretRedaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

@ApplicationScoped
@Path("/api/admin/settings")
@Produces(MediaType.APPLICATION_JSON)
public class SettingsAdminResource {

    private static final Logger LOG = Logger.getLogger(SettingsAdminResource.class);

    @Inject
    ApplicationConfiguration applicationConfiguration;

    @GET
    @Path("/{key:.+}")
    public Response getSetting(@PathParam("key") String key) {
        String value = applicationConfiguration.getString(key);
        if (value == null) {
            return Response.status(404)
                    .entity(Map.of("error", "Setting not found: " + key))
                    .build();
        }
        // H-05: settings is a generic key/value store with no allow-list, so a secret
        // accidentally stored under a settings key must not be returned in plaintext.
        boolean sensitive = SecretRedaction.isSensitiveName(key);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("key", key);
        result.put("value", sensitive ? null : value);
        result.put("redacted", sensitive);
        return Response.ok(result).build();
    }

    @PUT
    @Path("/{key:.+}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response setSetting(@PathParam("key") String key, String body) {
        try {
            String value = JsonParser.parseString(body)
                    .getAsJsonObject()
                    .get("value")
                    .getAsString();
            applicationConfiguration.set(key, value);
            if (isSecurityRelevantKey(key)) {
                LOG.warnf("Admin settings: security-relevant key '%s' changed via /api/admin/settings", key);
            }
            return Response.noContent().build();
        } catch (Exception e) {
            return Response.status(400)
                    .entity(Map.of("error", String.valueOf(e.getMessage())))
                    .build();
        }
    }

    /**
     * Keys that control admin/HTTP security behavior; changing them at runtime via
     * this generic endpoint is logged at WARN so it is visible rather than silent.
     */
    private static boolean isSecurityRelevantKey(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.startsWith("mcp.admin.") || lower.startsWith("quarkus.http.");
    }
}
