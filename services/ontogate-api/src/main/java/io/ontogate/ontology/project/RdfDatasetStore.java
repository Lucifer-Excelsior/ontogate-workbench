// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.UUID;

import jakarta.annotation.PreDestroy;
import org.apache.jena.query.Dataset;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.system.Txn;
import org.apache.jena.tdb2.TDB2Factory;
import org.apache.jena.tdb2.sys.TDBInternal;
import org.apache.jena.sparql.core.DatasetGraph;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;

@Repository
public class RdfDatasetStore {
    // Ownership covers cooperating RdfDatasetStore instances in this defining class loader.
    // Failed/unknown acquisitions stay reserved until external controlled recovery/JVM teardown.
    private static final Map<Path, Object> OWNERS = new HashMap<>();
    private enum State { OPEN, CLOSING, CLOSED, FAILED }
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock(true);
    private final Path directory;
    private final Object owner = new Object();
    private final Dataset dataset;
    private final DatasetGraph ownedGraph;
    private volatile State state = State.OPEN;
    private Throwable closeFailure;

    public RdfDatasetStore(@Value("${ontology.platform.dataset-directory}") String directory) {
        this.directory = canonicalDirectory(directory);
        synchronized (OWNERS) {
            for (Path occupied : OWNERS.keySet()) {
                try {
                    if (occupied.equals(this.directory) || Files.isSameFile(occupied, this.directory))
                        throw new IllegalStateException("TDB directory already owned or quarantined");
                } catch (IOException unresolvedAlias) {
                    throw new IllegalStateException("TDB ownership alias check unavailable", unresolvedAlias);
                }
            }
            OWNERS.put(this.directory, owner);
        }
        Dataset acquired = null;
        try {
            acquired = TDB2Factory.connectDataset(this.directory.toString());
            this.ownedGraph = Objects.requireNonNull(acquired.asDatasetGraph(), "TDB graph unavailable");
            this.dataset = acquired;
        } catch (RuntimeException | Error constructionFailure) {
            // connect may have partially populated Jena caches even when no graph was returned.
            // Without a captured graph, never reconnect or release the ownership reservation.
            if (acquired != null) {
                try { acquired.close(); }
                catch (RuntimeException | Error cleanupFailure) {
                    if (cleanupFailure != constructionFailure) constructionFailure.addSuppressed(cleanupFailure);
                }
            }
            throw constructionFailure;
        }
    }

    private static Path canonicalDirectory(String directory) {
        try {
            Path path = Path.of(directory).toAbsolutePath();
            Files.createDirectories(path);
            return path.toRealPath(); // Resolve symlink/.. using filesystem semantics, not lexical normalization.
        } catch (IOException failure) {
            throw new IllegalStateException("TDB canonical directory unavailable", failure);
        }
    }

    private void enterOperation() {
        lifecycle.readLock().lock();
        if (state != State.OPEN) {
            lifecycle.readLock().unlock();
            throw new IllegalStateException("TDB store is not open");
        }
    }

    public void saveRevision(String projectId, String revision, Model ontology, Model shapes) {
        if (ontology == null || ontology.isEmpty()) {
            throw new io.ontogate.ontology.changes.ChangeSetRejectedException(
                "Ontology graph cannot be empty; primary owl:Ontology declaration or statements must remain"
            );
        }
        enterOperation();
        try {
            Txn.executeWrite(dataset, () -> {
                saveImmutableGraph(graphName(projectId, revision, "ontology"), ontology);
                saveImmutableGraph(graphName(projectId, revision, "shapes"), shapes);
            });
        } finally { lifecycle.readLock().unlock(); }
    }

    public java.util.List<String> listNamedGraphs() {
        enterOperation();
        try {
            return Txn.calculateRead(dataset, () -> {
                var names = new java.util.ArrayList<String>();
                dataset.listNames().forEachRemaining(names::add);
                return java.util.List.copyOf(names);
            });
        } finally { lifecycle.readLock().unlock(); }
    }

    public void removeNamedGraphIfPresent(String name) {
        if (name == null || name.isBlank()) return;
        enterOperation();
        try {
            Txn.executeWrite(dataset, () -> {
                if (dataset.containsNamedModel(name)) dataset.removeNamedModel(name);
            });
        } finally { lifecycle.readLock().unlock(); }
    }

    public void removeRevisionIfPresent(String projectId, String revision) {
        if (projectId == null || revision == null || !revision.startsWith("sha256:")) return;
        enterOperation();
        try {
            String ontologyGraph = graphName(projectId, revision, "ontology");
            String shapesGraph = graphName(projectId, revision, "shapes");
            Txn.executeWrite(dataset, () -> {
                if (dataset.containsNamedModel(ontologyGraph)) dataset.removeNamedModel(ontologyGraph);
                if (dataset.containsNamedModel(shapesGraph)) dataset.removeNamedModel(shapesGraph);
            });
        } finally { lifecycle.readLock().unlock(); }
    }

    /** Only a server-allocated failed import handle can identify graphs for compensation. */
    public void removeRolledBackImport(ProjectService.PackageImportTarget target) {
        enterOperation();
        try {
            if(target.projectId()==null || target.completion()!=org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK
                || target.compensation()!=ProjectService.ImportCompensation.CONFIRMED_ROLLBACK)
                throw new IllegalArgumentException("Known rolled-back import required");
            Txn.executeWrite(dataset,()->importGraphNames(target).forEach(dataset::removeNamedModel));
        } finally { lifecycle.readLock().unlock(); }
    }

    public long importGraphCount(ProjectService.PackageImportTarget target) {
        enterOperation();
        try {
            return Txn.calculateRead(dataset,()->(long)importGraphNames(target).size());
        } finally { lifecycle.readLock().unlock(); }
    }

    private java.util.List<String> importGraphNames(ProjectService.PackageImportTarget target) {
        if(target.projectId()==null)return java.util.List.of();
        String prefix=target.projectId()+":revision:";
        var names=new java.util.ArrayList<String>();
        dataset.listNames().forEachRemaining(name->{
            if(name.startsWith(prefix) && name.substring(prefix.length()).matches("[a-f0-9]{64}:(ontology|shapes)"))names.add(name);
        });
        return names;
    }

    public Model loadOntology(String projectId, String revision) {
        enterOperation();
        try {
            return loadGraph(graphName(projectId, revision, "ontology"), false);
        } finally { lifecycle.readLock().unlock(); }
    }

    public Model loadShapes(String projectId, String revision) {
        enterOperation();
        try {
            return loadGraph(graphName(projectId, revision, "shapes"), true);
        } finally { lifecycle.readLock().unlock(); }
    }

    public boolean hasOntologyRevision(String projectId, String revision) {
        enterOperation();
        try {
            String name = graphName(projectId, revision, "ontology");
            return Txn.calculateRead(dataset, () -> dataset.containsNamedModel(name) && !dataset.getNamedModel(name).isEmpty());
        } finally { lifecycle.readLock().unlock(); }
    }

    public void verifyReadable() {
        enterOperation();
        try {
            Txn.executeRead(dataset, () -> dataset.containsNamedModel("urn:ontogate:readiness"));
        } finally { lifecycle.readLock().unlock(); }
    }

    public void verifyReadWrite() {
        enterOperation();
        try {
            String graphName = "urn:ontogate:readiness";
            String markerIri = graphName + ":" + UUID.randomUUID();
            Txn.executeWrite(dataset, () -> {
                Model graph = dataset.getNamedModel(graphName);
                graph.add(
                    graph.createResource(markerIri),
                    graph.createProperty("urn:ontogate:readiness:probe"),
                    graph.createTypedLiteral(true)
                );
            });
            try {
                boolean readable = Txn.calculateRead(dataset, () -> dataset.getNamedModel(graphName).containsResource(
                    dataset.getNamedModel(graphName).createResource(markerIri)
                ));
                if (!readable) throw new IllegalStateException("TDB2 readiness marker was not readable");
            } finally {
                Txn.executeWrite(dataset, () -> {
                    Model graph = dataset.getNamedModel(graphName);
                    graph.removeAll(graph.createResource(markerIri), null, null);
                    if (graph.isEmpty()) dataset.removeNamedModel(graphName);
                });
            }
        } finally { lifecycle.readLock().unlock(); }
    }

    private static final Map<String, String> STANDARD_PREFIXES = Map.of(
        "owl", "http://www.w3.org/2002/07/owl#",
        "rdf", "http://www.w3.org/1999/02/22-rdf-syntax-ns#",
        "rdfs", "http://www.w3.org/2000/01/rdf-schema#",
        "xsd", "http://www.w3.org/2001/XMLSchema#",
        "sh", "http://www.w3.org/ns/shacl#",
        "dcterms", "http://purl.org/dc/terms/",
        "skos", "http://www.w3.org/2004/02/skos/core#",
        "prov", "http://www.w3.org/ns/prov#"
    );

    private void saveImmutableGraph(String name, Model source) {
        Model target = dataset.getNamedModel(name);
        if (!target.isEmpty()) {
            if (!target.isIsomorphicWith(source)) throw new IllegalStateException("Revision graph is immutable: " + name);
            return;
        }
        // Copy triples directly at the Graph layer so TDB2's dataset-wide shared prefix table is never polluted across workspaces.
        org.apache.jena.graph.GraphUtil.addInto(target.getGraph(), source.getGraph());
    }

    private Model loadGraph(String name, boolean emptyGraphAllowed) {
        return Txn.calculateRead(dataset, () -> {
            if (!dataset.containsNamedModel(name)) {
                if (emptyGraphAllowed) return ModelFactory.createDefaultModel();
                throw new RevisionNotFoundException("Semantic revision graph not found: " + name);
            }
            Model copy = ModelFactory.createDefaultModel();
            org.apache.jena.graph.GraphUtil.addInto(copy.getGraph(), dataset.getNamedModel(name).getGraph());
            assignUsedStandardPrefixes(copy);
            return copy;
        });
    }

    public static void assignUsedStandardPrefixes(Model model) {
        java.util.Set<String> usedUris = new java.util.HashSet<>();
        model.listStatements().forEachRemaining(st -> {
            if (st.getSubject().isURIResource()) usedUris.add(st.getSubject().getURI());
            usedUris.add(st.getPredicate().getURI());
            if (st.getObject().isURIResource()) usedUris.add(st.getObject().asResource().getURI());
            else if (st.getObject().isLiteral() && st.getObject().asLiteral().getDatatypeURI() != null) {
                usedUris.add(st.getObject().asLiteral().getDatatypeURI());
            }
        });
        // Remove any unused prefix currently attached to the model
        for (var entry : new java.util.HashMap<>(model.getNsPrefixMap()).entrySet()) {
            String ns = entry.getValue();
            if (usedUris.stream().noneMatch(uri -> uri.startsWith(ns))) {
                model.removeNsPrefix(entry.getKey());
            }
        }
        // Attach standard W3C prefixes only when actually referenced by triples in this graph
        for (var std : STANDARD_PREFIXES.entrySet()) {
            String ns = std.getValue();
            if (model.getNsURIPrefix(ns) == null && model.getNsPrefixURI(std.getKey()) == null
                && usedUris.stream().anyMatch(uri -> uri.startsWith(ns))) {
                model.setNsPrefix(std.getKey(), ns);
            }
        }
    }

    private static String graphName(String projectId, String revision, String component) {
        if (revision == null || !revision.startsWith("sha256:")) {
            throw new IllegalArgumentException("Invalid revision identifier");
        }
        return projectId + ":revision:" + revision.substring("sha256:".length()) + ":" + component;
    }

    @PreDestroy
    public synchronized void close() {
        if (state == State.CLOSED) return;
        if (state == State.FAILED) throw new IllegalStateException("TDB close failed; directory quarantined", closeFailure);
        state = State.CLOSING; // Reject new operations before waiting for the current operations/Txn.end.
        boolean locked = false;
        try {
            try { locked = lifecycle.writeLock().tryLock(10, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("TDB close interrupted; directory quarantined", interrupted);
            }
            if (!locked) throw new IllegalStateException("TDB close timed out; directory quarantined");
            synchronized (OWNERS) {
                if (OWNERS.get(directory) != owner) throw new IllegalStateException("TDB directory ownership lost");
            }
            Throwable failure = null;
            try { dataset.close(); }
            catch (RuntimeException | Error first) { failure = first; }
            try {
                // Jena 6.1.0 internal API: default nonforce overload, original graph only.
                TDBInternal.expel(ownedGraph);
            } catch (RuntimeException | Error next) {
                if (failure == null) failure = next;
                else if (failure != next) failure.addSuppressed(next);
            }
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
            synchronized (OWNERS) {
                if (!OWNERS.remove(directory, owner)) throw new IllegalStateException("TDB ownership release failed");
                state = State.CLOSED;
            }
        } catch (RuntimeException | Error failure) {
            closeFailure = failure;
            state = State.FAILED; // No retry/expel against a potentially partially closed Location.
            throw failure;
        } finally {
            if (locked) lifecycle.writeLock().unlock();
        }
    }
}
