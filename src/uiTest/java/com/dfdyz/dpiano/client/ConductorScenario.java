package com.dfdyz.dpiano.client;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.client.conductor.ConductorTracks;
import com.dfdyz.dpiano.client.conductor.TrackSettings;
import com.dfdyz.dpiano.client.conductor.RemoteTracks;
import com.dfdyz.dpiano.common.network.TrackEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import org.ywzj.midi.entity.InstrumentEntity;
import com.dfdyz.dpiano.common.network.ProfileTransfer;
import com.dfdyz.dpiano.common.storage.ProfileFiles;
import com.dfdyz.dpiano.common.component.PianoProfile;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import com.dfdyz.dpiano.common.config.UploadPolicy;
import com.dfdyz.dpiano.client.screen.TrackPianoScreen;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorScreen;
import com.dfdyz.dpiano.registries.ModInstruments;
import com.lowdragmc.lowdraglib2.registry.RegistrationEnvironment;
import com.lowdragmc.lowdraglib2.registry.annotation.LDLRegisterClient;
import com.lowdragmc.lowdraglib2.uitest.*;
import com.sighs.apricityui.event.Event;
import com.sighs.apricityui.init.Element;
import java.io.File;
import javax.sound.midi.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import org.ywzj.midi.all.AllInstruments;
import org.ywzj.midi.gui.screen.ConductorScreen;
import org.ywzj.midi.storage.MidiFiles;

@LDLRegisterClient(name = "conductor", group = "dussek_piano", registry = UIScenario.REGISTRY,
        environment = RegistrationEnvironment.DEV_ONLY)
public class ConductorScenario implements UIScenario {
    private InstrumentEntity keyboard;
    private File score;
    private final UUID[] routes = {UUID.randomUUID(), UUID.randomUUID()};
    private java.nio.file.Path exported;
    private ConductorScreen screen;
    private Element el(String id) { return screen.getLinkedDocument().getElementById(id); }

    private void choose(String id, int index) {
        var select = el(id);
        select.setSelectedIndex(index);
        select.dispatchEvent(new Event(select, "change"));
    }

    private void instrument(ResourceLocation id) {
        var instruments = AllInstruments.getInstruments().stream().filter(i -> !"aa775".equals(i.getName())).toList();
        choose("instrument", instruments.indexOf(AllInstruments.fromId(id)) + 1);
    }

    private void open() {
        screen = new ConductorScreen(Component.literal("Conductor"));
        net.minecraft.client.Minecraft.getInstance().setScreen(screen);
        choose("midi", MidiFiles.getMids().indexOf(score.toPath()) + 1);
        el("open").click();
    }

    @Override public void configure(ScenarioOptions options) {
        options.requiresWorld(true).guiScale(2).defaultSettleMs(80).defaultTimeoutMs(15000);
    }

    @Override public void define(ScenarioBuilder s) {
        s.server("stage", sc -> {
            for (var pos : BlockPos.betweenClosed(20, 64, 3, 30, 64, 14)) {
                sc.level().setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
            }
        }).teleportPlayer(25.5, 65, 6.5, 0, 15).waitMs(500);
        PianoScenario.placeGrand(s, new BlockPos(25, 64, 8), piano -> keyboard = piano);
        s.step("open two parts", ctx -> {
            score = PianoScenario.score();
            try {
                var sequence = MidiSystem.getSequence(score);
                var second = sequence.createTrack();
                second.add(new MidiEvent(new MetaMessage(3, "Bell 1".getBytes(), 6), 0));
                second.add(new MidiEvent(new ShortMessage(0x92, 60, 110), 0));
                second.add(new MidiEvent(new ShortMessage(0x82, 60, 0), 960));
                MidiSystem.write(sequence, 1, score);
            } catch (Exception e) { throw new AssertionError(e); }
            open();
        }).check("hidden without synth", ctx -> el("dp-track-settings").getClassList().contains("hidden"))
          .step("Surge", ctx -> instrument(ModInstruments.SURGE))
          .screenshot("part")
          .step("settings", ctx -> el("dp-track-settings").click()).awaitScreen(SurgeEditorScreen.class)
          .waitUntil("loaded", ctx -> ConductorTracks.soundFor(0).surge.controller.snapshot().parameters().size() == 766)
          .step("edit", ctx -> {
              var controller = ConductorTracks.soundFor(0).surge.controller;
              controller.setParameter(controller.snapshot().generation(), 4, .42f);
              ctx.mc().screen.onClose();
          }).awaitScreen(ConductorScreen.class).waitMs(400)
          .step("export", ctx -> {
              var key = TrackSettings.key(score.toPath(), 0, "NA", true);
              var id = ProfileTransfer.trackId(ctx.requirePlayer().getUUID(), key, true);
              exported = com.dfdyz.dpiano.client.command.ProfileCommands.directory().resolve(id.toString());
              el("dp-track-export").click();
          }).waitUntil("export created", ctx -> java.nio.file.Files.isRegularFile(exported))
          .step("replace local patch", ctx -> {
              try {
                  var profile = (SurgeProfile) ProfileFiles.read(exported, true);
                  var updated = profile.update(java.util.UUID.randomUUID(), "", .65f, 16, java.util.List.of());
                  ProfileFiles.write(exported, ProfileFiles.encode(updated));
              } catch (java.io.IOException e) { throw new AssertionError(e); }
              el("dp-track-upload").click();
          }).screenshot("upload")
          .step("upload", ctx -> {
              var options = el("dp-track-files").getOptions();
              for (int i = 1; i < options.size(); i++) {
                  if (options.get(i).getTextContent().equals(exported.getFileName().toString())) {
                      choose("dp-track-files", i);
                      return;
                  }
              }
              throw new AssertionError("missing profile option " + options.stream().map(option -> option.getTextContent()).toList());
          }).waitMs(350)
          .step("reload", ctx -> {
              ConductorTracks.clear();
              open();
              screen.getLinkedDocument().querySelectorAll(".channel-name").get(1).click();
              instrument(ModInstruments.GRAND_A);
              el("dp-track-settings").click();
          }).awaitScreen(TrackPianoScreen.class).waitMs(350).screenshot("piano")
          .step("close piano", ctx -> {
              var doc = ctx.screenAs(TrackPianoScreen.class).getLinkedDocument();
              if (doc.getElementById("dp-panel").getClassList().contains("hidden")) throw new AssertionError("hidden piano");
              var variant = doc.getElementById("variant");
              variant.setSelectedIndex(2);
              variant.dispatchEvent(new Event(variant, "change"));
              ctx.mc().screen.onClose();
          }).awaitScreen(ConductorScreen.class)
          .waitMs(350).server("read both UUID profiles from world", sc -> {
              if (!UploadPolicy.allows(sc.player())) throw new AssertionError("singleplayer owner denied");
              var root = ProfileFiles.root(sc.level().getServer());
              var owner = sc.player().getUUID();
              var pianoId = ProfileTransfer.trackId(owner, TrackSettings.key(score.toPath(), 1, "Bell 1", false), false);
              var surgeId = ProfileTransfer.trackId(owner, TrackSettings.key(score.toPath(), 0, "NA", true), true);
              try {
                  var piano = (PianoProfile) ProfileFiles.read(ProfileFiles.path(root, pianoId, false), false);
                  var surge = (SurgeProfile) ProfileFiles.read(ProfileFiles.path(root, surgeId, true), true);
                  if (piano.tone().ordinal() != 1 || surge.edits().isEmpty() || surge.volume() != .65f) throw new AssertionError("wrong profile");
              } catch (java.io.IOException e) { throw new AssertionError(e); }
          })
          .step("play", ctx -> {
              instrument(ModInstruments.SURGE);
              el("play").click();
          }).waitUntil("two active parts", ctx -> ConductorTracks.soundFor(0) != null && ConductorTracks.soundFor(1) != null
                  && ConductorTracks.soundFor(0).stream.outputAttackNanos(67) > 0
                  && ConductorTracks.soundFor(1).stream.outputAttackNanos(60) > 0)
          .check("persistent edit and independent named part", ctx -> {
              var a = ConductorTracks.soundFor(0);
              var b = ConductorTracks.soundFor(1);
              DussekPiano.LOGGER.info("Conductor queue {} / {} ms, simultaneous attack delta {} ms",
                      a.stream.queueLatency() / 1e6, b.stream.queueLatency() / 1e6,
                      (a.stream.outputAttackNanos(67) - b.stream.outputAttackNanos(60)) / 1e6);
              return a.source == keyboard && b.source == keyboard && a.stream != b.stream
                      && a.surge.sync.profile().volume() == .65f && !a.surge.sync.profile().edits().isEmpty() && b.surge.sync.profile().patchId().endsWith("Bell 1.fxp")
                      && a.stream.outputAttackNanos(67) > 0;
          }).step("stop", ctx -> {
              el("play").click();
              screen.onClose();
          }).server("relay two saved parts at one location", sc -> {
              var player = sc.player();
              int instrument = keyboard.getId();
              var root = ProfileFiles.root(sc.level().getServer());
              for (int i = 0; i < routes.length; i++) {
                  var key = TrackSettings.key(score.toPath(), i, i == 0 ? "NA" : "Bell 1", true);
                  var id = ProfileTransfer.trackId(player.getUUID(), key, true);
                  try {
                      var profile = ProfileFiles.read(ProfileFiles.path(root, id, true), true);
                      var header = new TrackEvent(routes[i], TrackEvent.OPEN, player.getId(), instrument, 0, 0, id, true,
                              -1, 1, ProfileFiles.encode(profile));
                      PacketDistributor.sendToPlayer(player, header);
                      PacketDistributor.sendToPlayer(player, header.event(TrackEvent.CLOCK, 0, 0, 120, 1));
                      PacketDistributor.sendToPlayer(player, header.event(0x90, 60 + i, 100, 0, 0));
                  } catch (java.io.IOException e) { throw new AssertionError(e); }
              }
          }).waitUntil("listener received both notes", ctx -> {
              for (int i = 0; i < routes.length; i++) {
                  var sound = RemoteTracks.soundFor(routes[i]);
                  if (sound == null || sound.stream.outputAttackNanos(60 + i) == 0) return false;
              }
              return true;
          }).check("listener uses independent track patches", ctx -> {
              var a = RemoteTracks.soundFor(routes[0]);
              var b = RemoteTracks.soundFor(routes[1]);
              return a.source == keyboard && b.source == keyboard && a.stream != b.stream && a.surge.sync.profile().volume() == .65f
                      && b.surge.sync.profile().patchId().endsWith("Bell 1.fxp");
          }).server("end both voices", sc -> {
              for (var route : routes) {
                  var header = TrackEvent.open(route, sc.player().getId(), -1, route, true, -1, 1);
                  PacketDistributor.sendToPlayer(sc.player(), header.event(TrackEvent.CLOSE, 0, 0, 0, 0));
              }
          }).waitUntil("listener released both voices", ctx -> RemoteTracks.soundFor(routes[0]) == null
                  && RemoteTracks.soundFor(routes[1]) == null)
          .step("cleanup", ctx -> {
              exported.toFile().delete();
              score.delete();
              new File(MidiFiles.MID_PATH.getParentFile(), "conductor_config/" + score.getName() + ".cc").delete();
          });
    }
}
