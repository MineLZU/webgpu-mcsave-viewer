package io.github.minelzu.wgpu_mcsave_viewer;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

import net.minecraft.util.Identifier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ProjectArgos implements ModInitializer {
	public static final String MOD_ID = "argos_panoptes";

	// This logger is used to write text to the console and the log file.
	// It is considered best practice to use your mod id as the logger's name.
	// That way, it's clear which mod wrote info, warnings, and errors.
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	@Override
	public void onInitialize() {
		ArgosCapture capture = ArgosCapture.get();
		ServerLifecycleEvents.SERVER_STARTED.register(capture::onServerStarted);
		ServerLifecycleEvents.SERVER_STOPPED.register(capture::onServerStopped);
		ServerTickEvents.END_SERVER_TICK.register(capture::onEndTick);
		ServerChunkEvents.CHUNK_LOAD.register((world, chunk) -> capture.onChunkLoad(world, chunk));
		ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> capture.onChunkUnload(world, chunk));
		LOGGER.info("Project Argos viewer capture is enabled");
	}

	public static Identifier id(String path) {
		return Identifier.of(MOD_ID, path);
	}
}
