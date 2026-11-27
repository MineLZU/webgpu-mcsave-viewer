use std::collections::HashSet;
use viewer_protocol::*;
use viewer_world_state::{BlockLookup, SECTION_BUDGET, WorldState};

fn hello() -> Message {
    Message::Hello(Hello {
        protocol_version: PROTOCOL_VERSION,
        session_id: 1,
        game_version: "1.21.11".into(),
        dictionary_hash: [0; 32],
        assets_hash: [0; 32],
        block_state_count: 100,
        biome_count: 4,
        dimensions: vec![Dimension {
            id: "minecraft:overworld".into(),
            min_y: -64,
            height: 384,
        }],
    })
}

fn snapshot(x: i32, y: i32, z: i32) -> Message {
    Message::SectionSnapshot(SectionSnapshot {
        pos: SectionPos {
            dimension: 0,
            x,
            y,
            z,
        },
        revision: 1,
        light_revision: 1,
        blocks: Paletted::Single(1),
        biomes: Paletted::Single(0),
        sky_light: LightLayer::Unknown,
        block_light: LightLayer::Unknown,
    })
}

fn started(view_from: i32, view_to: i32) -> WorldState {
    let mut world = WorldState::default();
    world.apply(&hello()).unwrap();
    world.set_view(
        0,
        vec![ChunkRange {
            min_x: view_from,
            min_z: 0,
            max_x: view_to,
            max_z: 2,
        }],
    );
    world
}

fn held(world: &WorldState, x: i32, y: i32, z: i32) -> bool {
    world
        .section(&SectionPos {
            dimension: 0,
            x,
            y,
            z,
        })
        .is_some()
}

/// 24 Sections per column in this dimension, one column per call.
fn fill(world: &mut WorldState, x: i32, z: i32) {
    for y in -4..20 {
        world.apply(&snapshot(x, y, z)).unwrap();
    }
}

/// Every Section a walk over `100..columns` would have produced, minus what is still held.
fn dropped_after_a_walk(world: &WorldState, columns: i32) -> Vec<SectionPos> {
    let held: HashSet<SectionPos> = world.held_sections().into_iter().collect();
    let mut dropped = Vec::new();
    for x in 100..columns {
        for y in -4..20 {
            let pos = SectionPos {
                dimension: 0,
                x,
                y,
                z: 0,
            };
            if !held.contains(&pos) {
                dropped.push(pos);
            }
        }
    }
    dropped
}

#[test]
fn a_long_walk_stays_within_the_budget_and_keeps_the_view() {
    let mut world = started(0, 2);
    for x in 100..600 {
        fill(&mut world, x, 0);
    }
    for x in 0..3 {
        for z in 0..3 {
            fill(&mut world, x, z);
        }
    }
    assert!(
        world.section_count() <= SECTION_BUDGET,
        "held {} Sections",
        world.section_count()
    );
    for x in 0..3 {
        for z in 0..3 {
            for y in -4..20 {
                assert!(
                    held(&world, x, y, z),
                    "view Section ({x}, {y}, {z}) was dropped"
                );
            }
        }
    }
    assert!(
        !dropped_after_a_walk(&world, 600).is_empty(),
        "the walk should have outgrown the budget"
    );
}

#[test]
fn a_dropped_section_reads_as_unknown_not_air() {
    let mut world = started(0, 2);
    for x in 100..600 {
        fill(&mut world, x, 0);
    }
    let dropped = dropped_after_a_walk(&world, 600);
    let pos = dropped.first().expect("the walk outgrew the budget");
    assert_eq!(
        world.block(0, pos.x * 16, pos.y * 16, pos.z * 16),
        BlockLookup::Unknown,
        "an evicted Section is unknown, never air"
    );
}

#[test]
fn an_evicted_section_comes_back_with_a_fresh_snapshot() {
    let mut world = started(0, 2);
    for x in 100..600 {
        fill(&mut world, x, 0);
    }
    let pos = dropped_after_a_walk(&world, 600)
        .into_iter()
        .next()
        .expect("the walk outgrew the budget");
    assert!(!held(&world, pos.x, pos.y, pos.z));
    world.take_dirty();
    world.apply(&snapshot(pos.x, pos.y, pos.z)).unwrap();
    assert!(held(&world, pos.x, pos.y, pos.z));
    assert_eq!(
        world.block(0, pos.x * 16, pos.y * 16, pos.z * 16),
        BlockLookup::State(1)
    );
    assert_eq!(
        world.take_dirty().len(),
        27,
        "the returning Section and its neighbours are remeshed, not the whole world"
    );
}
