/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.maven.lifecycle.internal;

import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;

import org.apache.maven.api.MonotonicClock;
import org.apache.maven.execution.BuildSuccess;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.execution.ProjectExecutionEvent;
import org.apache.maven.execution.ProjectExecutionListener;
import org.apache.maven.internal.transformation.TransformerManager;
import org.apache.maven.lifecycle.LifecycleExecutionException;
import org.apache.maven.lifecycle.MavenExecutionPlan;
import org.apache.maven.lifecycle.internal.builder.BuilderCommon;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;

/**
 * <p>
 * Builds one or more lifecycles for a full module
 * </p>
 * <strong>NOTE:</strong> This class is not part of any public api and can be changed or deleted without prior notice.
 *
 * @since 3.0
 */
@Named
@Singleton
public class LifecycleModuleBuilder {

    private final MojoExecutor mojoExecutor;
    private final BuilderCommon builderCommon;
    private final ExecutionEventCatapult eventCatapult;
    private final ProjectExecutionListener projectExecutionListener;
    private final TransformerManager transformerManager;

    @Inject
    public LifecycleModuleBuilder(
            MojoExecutor mojoExecutor,
            BuilderCommon builderCommon,
            ExecutionEventCatapult eventCatapult,
            List<ProjectExecutionListener> listeners,
            TransformerManager transformerManager) {
        this.mojoExecutor = mojoExecutor;
        this.builderCommon = builderCommon;
        this.eventCatapult = eventCatapult;
        this.projectExecutionListener = new CompoundProjectExecutionListener(listeners);
        this.transformerManager = transformerManager;
    }

    public void buildProject(
            MavenSession session, ReactorContext reactorContext, MavenProject currentProject, TaskSegment taskSegment) {
        buildProject(session, session, reactorContext, currentProject, taskSegment);
    }

    public void buildProject(
            MavenSession session,
            MavenSession rootSession,
            ReactorContext reactorContext,
            MavenProject currentProject,
            TaskSegment taskSegment) {
        buildProject(session, rootSession, reactorContext, currentProject, taskSegment, false);
    }

    public DeferredRootBuild buildProjectWithDeferredRootAggregators(
            MavenSession session, ReactorContext reactorContext, MavenProject project, TaskSegment taskSegment) {
        return buildProjectWithDeferredRootAggregators(session, session, reactorContext, project, taskSegment);
    }

    public DeferredRootBuild buildProjectWithDeferredRootAggregators(
            MavenSession session,
            MavenSession rootSession,
            ReactorContext reactorContext,
            MavenProject project,
            TaskSegment taskSegment) {
        return buildProject(session, rootSession, reactorContext, project, taskSegment, true);
    }

    private DeferredRootBuild buildProject(
            MavenSession session,
            MavenSession rootSession,
            ReactorContext reactorContext,
            MavenProject currentProject,
            TaskSegment taskSegment,
            boolean reserveRootAggregators) {
        session.setCurrentProject(currentProject);

        Instant buildStartTime = MonotonicClock.now();
        boolean successReported = false;

        try {

            if (reactorContext.getReactorBuildStatus().isHaltedOrBlacklisted(currentProject)) {
                eventCatapult.fire(ExecutionEvent.Type.ProjectSkipped, session, null);
                return null;
            }

            transformerManager.injectTransformedArtifacts(session.getRepositorySession(), currentProject);

            BuilderCommon.attachToThread(currentProject);

            projectExecutionListener.beforeProjectExecution(new ProjectExecutionEvent(session, currentProject));

            eventCatapult.fire(ExecutionEvent.Type.ProjectStarted, session, null);

            MavenExecutionPlan executionPlan =
                    builderCommon.resolveBuildPlan(session, currentProject, taskSegment, new HashSet<>());
            List<MojoExecution> mojoExecutions = executionPlan.getMojoExecutions();
            RootAggregatorExecutionPlan partition = reserveRootAggregators
                    ? RootAggregatorExecutionPlan.partition(session, currentProject, taskSegment, executionPlan)
                    : null;

            projectExecutionListener.beforeProjectLifecycleExecution(
                    new ProjectExecutionEvent(session, currentProject, mojoExecutions));
            boolean hasDeferredExecutions =
                    partition != null && !partition.getDeferredExecutions().isEmpty();
            mojoExecutor.execute(session, hasDeferredExecutions ? partition.getProjectExecutions() : mojoExecutions);

            if (hasDeferredExecutions) {
                return new DeferredRootBuild(partition, buildStartTime);
            }

            Instant buildEndTime = MonotonicClock.now();

            successReported = true;
            projectExecutionListener.afterProjectExecutionSuccess(
                    new ProjectExecutionEvent(session, currentProject, mojoExecutions));

            reactorContext
                    .getResult()
                    .addBuildSummary(new BuildSuccess(currentProject, Duration.between(buildStartTime, buildEndTime)));

            eventCatapult.fire(ExecutionEvent.Type.ProjectSucceeded, session, null);
        } catch (Throwable t) {
            builderCommon.handleBuildError(reactorContext, rootSession, session, currentProject, t, buildStartTime);

            if (!successReported) {
                projectExecutionListener.afterProjectExecutionFailure(
                        new ProjectExecutionEvent(session, currentProject, t));
            }

            // rethrow original errors and runtime exceptions
            if (t instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (t instanceof Error error) {
                throw error;
            }
        } finally {
            session.setCurrentProject(null);

            Thread.currentThread().setContextClassLoader(reactorContext.getOriginalContextClassLoader());
        }
        return null;
    }

    /**
     * Completes the deferred root if all other projects of the build succeeded, see
     * {@link #completeDeferredRootProject(MavenSession, MavenSession, ReactorContext, DeferredRootBuild, boolean)}.
     */
    public void completeDeferredRootProject(
            MavenSession session,
            ReactorContext reactorContext,
            DeferredRootBuild deferred,
            ProjectBuildList projectBuilds) {
        completeDeferredRootProject(session, session, reactorContext, deferred, projectBuilds);
    }

    /**
     * Completes the deferred root if all other projects of the build succeeded, see
     * {@link #completeDeferredRootProject(MavenSession, MavenSession, ReactorContext, DeferredRootBuild, boolean)}.
     */
    public void completeDeferredRootProject(
            MavenSession session,
            MavenSession rootSession,
            ReactorContext reactorContext,
            DeferredRootBuild deferred,
            ProjectBuildList projectBuilds) {
        completeDeferredRootProject(
                session,
                rootSession,
                reactorContext,
                deferred,
                requiredWorkSucceeded(rootSession, projectBuilds, deferred.plan.getProject()));
    }

    public void completeDeferredRootProject(
            MavenSession session,
            ReactorContext reactorContext,
            DeferredRootBuild deferred,
            boolean requiredWorkSucceeded) {
        completeDeferredRootProject(session, session, reactorContext, deferred, requiredWorkSucceeded);
    }

    public void completeDeferredRootProject(
            MavenSession session,
            MavenSession rootSession,
            ReactorContext reactorContext,
            DeferredRootBuild deferred,
            boolean requiredWorkSucceeded) {
        if (deferred.completed) {
            throw new IllegalStateException("The deferred root build is already complete");
        }
        deferred.completed = true;
        MavenProject project = deferred.plan.getProject();
        MavenProject previousProject = session.getCurrentProject();
        ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        session.setCurrentProject(project);
        try {
            BuilderCommon.attachToThread(project);
            if (!requiredWorkSucceeded) {
                throw new LifecycleExecutionException(
                        "Deferred root aggregators were skipped because selected reactor work did not succeed.",
                        null,
                        project);
            }
            mojoExecutor.execute(session, deferred.plan.getDeferredExecutions());
            projectExecutionListener.afterProjectExecutionSuccess(new ProjectExecutionEvent(
                    session, project, deferred.plan.getCompletePlan().getMojoExecutions()));
            reactorContext
                    .getResult()
                    .addBuildSummary(
                            new BuildSuccess(project, Duration.between(deferred.buildStartTime, MonotonicClock.now())));
            eventCatapult.fire(ExecutionEvent.Type.ProjectSucceeded, session, null);
        } catch (Throwable t) {
            builderCommon.handleBuildError(reactorContext, rootSession, session, project, t, deferred.buildStartTime);
            projectExecutionListener.afterProjectExecutionFailure(new ProjectExecutionEvent(session, project, t));
            if (t instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (t instanceof Error error) {
                throw error;
            }
        } finally {
            session.setCurrentProject(previousProject);
            Thread.currentThread().setContextClassLoader(previousLoader);
        }
    }

    /**
     * Finds the reactor root whose aggregators on a deferred phase run after all other projects of this build, so
     * that a legacy builder builds it in two halves. This applies to a build of exactly one lifecycle task with the
     * single-threaded builder, or with the multithreaded builder and more than one thread, when the execution root
     * is the top-level project and binds at least one goal to a deferred phase. Multiple tasks and command-line
     * goals keep their existing execution order.
     *
     * @param session the session of the build
     * @param projectBuilds the projects of the build
     * @param taskSegments the task segments of the build
     * @return the root's segment, or {@code null} if no root aggregators are deferred
     */
    public ProjectSegment findDeferrableRoot(
            MavenSession session, ProjectBuildList projectBuilds, List<TaskSegment> taskSegments) {
        String builderId = session.getRequest().getBuilderId();
        int workers = session.getRequest().getDegreeOfConcurrency();
        boolean sequential = "singlethreaded".equals(builderId) && workers == 1;
        boolean legacy = sequential || ("multithreaded".equals(builderId) && workers > 1);
        if (!legacy || taskSegments.size() != 1 || projectBuilds.isEmpty()) {
            return null;
        }
        TaskSegment segment = taskSegments.get(0);
        if (segment.isAggregating()
                || segment.getTasks().size() != 1
                || !(segment.getTasks().get(0) instanceof LifecycleTask)) {
            return null;
        }
        MavenProject root = session.getTopLevelProject();
        if (root == null || !root.isExecutionRoot()) {
            return null;
        }
        ProjectSegment rootSegment = projectBuilds.findByMavenProject(root);
        // A sequential build runs the root first; that is only safe if no other project precedes it.
        if (rootSegment == null
                || rootSegment.getTaskSegment() != segment
                || (sequential && projectBuilds.get(0) != rootSegment)) {
            return null;
        }
        // Cheap pre-check on the model; which executions are actually deferred is decided by partition().
        boolean bindsDeferredPhase = root.getBuildPlugins().stream()
                .flatMap(plugin -> plugin.getExecutions().stream())
                .anyMatch(execution ->
                        RootAggregatorExecutionPlan.isDeferredPhase(execution.getPhase(), sequential, segment)
                                && !execution.getGoals().isEmpty());
        return bindsDeferredPhase ? rootSegment : null;
    }

    /**
     * Tells whether all projects of the build except the root succeeded, so that the root's deferred aggregators may
     * run. Build summaries also catch failed or skipped work when {@code --fail-never} masks exceptions.
     */
    private static boolean requiredWorkSucceeded(
            MavenSession session, ProjectBuildList projectBuilds, MavenProject root) {
        return !session.getResult().hasExceptions()
                && projectBuilds.getProjects().stream()
                        .filter(project -> project != root)
                        .allMatch(project -> session.getResult().getBuildSummary(project) instanceof BuildSuccess);
    }

    public static final class DeferredRootBuild {
        private final RootAggregatorExecutionPlan plan;
        private final Instant buildStartTime;
        private boolean completed;

        private DeferredRootBuild(RootAggregatorExecutionPlan plan, Instant buildStartTime) {
            this.plan = plan;
            this.buildStartTime = buildStartTime;
        }
    }
}
