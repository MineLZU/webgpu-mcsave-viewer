//! The browser's copy of the world: Section state keyed by session, dimension and position, updated from
//! display-protocol messages and versioned independently of any GPU mesh.
//!
//! Every message is applied as it arrives; visibility never blocks state. A change marks its Section and
//! the 26 around it dirty, because a mesh samples neighbours for faces, AO, fluids and light. A delta whose
//! base does not match the held revision is not applied: its Section is queued for a resync instead.
//!
//! Held state is bounded. The subscription drives eviction: columns that leave it are dropped, and a hard
//! budget drops whatever is farthest from the view, so a long walk cannot grow the map without end.

use std::collections::{HashMap, HashSet};
use viewer_protocol::{
    ChunkRange, ChunkState, Hello, LightLayer, Message, ProtocolError, SectionPos, SessionBounds,
    cell_index,
};

/// Sections one state may hold. A full subscription is 289 columns by 24 Sections - 6936 - so this leaves
/// room for the neighbouring columns a mesh samples and for a subscription that has just moved.
pub const SECTION_BUDGET: usize = 8192;

/// One held Section: dense cells so deltas and mesh sampling are plain indexing.
#[derive(Debug, Clone)]
pub struct SectionState {
    pub revision: u64,
    pub light_revision: u64,
    pub blocks: Box<[u32; 4096]>,
    pub biomes: [u32; 64],
    pub sky_light: LightLayer,
    pub block_light: LightLayer,
}

/// What is known about one block position.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BlockLookup {
    /// No snapshot held for its Section: not air, just unknown.
    Unknown,
    /// Above or below the dimension's build range.
    OutsideWorld,
    State(u32),
}

/// What applying one message did, for the caller's logging and scheduling.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Applied {
    SessionStarted,
    Changed,
    /// Older than or equal to what is held; nothing changed.
    Stale,
    /// A delta on a revision this state does not hold; its Section now awaits a resync.
    NeedsResync,
    Ignored,
}

#[derive(Default)]
pub struct WorldState {
    session: Option<(Hello, SessionBounds)>,
    sections: HashMap<SectionPos, SectionState>,
    columns: HashMap<(u16, i32, i32), ChunkState>,
    dirty: HashSet<SectionPos>,
    resync: HashSet<SectionPos>,
    view: Option<View>,
}

/// The columns the browser has asked for, so eviction can tell what is still wanted.
///
/// A `Hello` clears it: the subscription that follows is a fresh one, and keeping the old extent would make
/// the first snapshots of the new session look unwanted.
#[derive(Debug, Clone)]
struct View {
    dimension: u16,
    ranges: Vec<(i32, i32, i32, i32)>,
}

impl View {
    fn contains(&self, pos: &SectionPos) -> bool {
        self.dimension == pos.dimension
            && self.ranges.iter().any(|&(min_x, min_z, max_x, max_z)| {
                (min_x..=max_x).contains(&pos.x) && (min_z..=max_z).contains(&pos.z)
            })
    }

    /// Squared distance from the member of [Self] nearest to `pos`, in columns; `i64` because a walk far from
    /// the origin would overflow an `i32` square.
    fn distance(&self, pos: &SectionPos) -> i64 {
        if self.dimension != pos.dimension {
            return i64::MAX;
        }
        self.ranges
            .iter()
            .map(|&(min_x, min_z, max_x, max_z)| {
                let dx = (min_x - pos.x).max(0).max(pos.x - max_x) as i64;
                let dz = (min_z - pos.z).max(0).max(pos.z - max_z) as i64;
                dx * dx + dz * dz
            })
            .min()
            .unwrap_or(i64::MAX)
    }
}

impl WorldState {
    pub fn hello(&self) -> Option<&Hello> {
        self.session.as_ref().map(|(hello, _)| hello)
    }

    /// Records the subscription the host has just sent, so eviction knows which Sections are still wanted.
    /// Nothing is removed here: a column that leaves the view keeps its state until the budget needs room,
    /// which is what makes walking back into it free.
    pub fn set_view(&mut self, dimension: u16, ranges: Vec<ChunkRange>) {
        self.view = Some(View {
            dimension,
            ranges: ranges
                .into_iter()
                .map(|range| (range.min_x, range.min_z, range.max_x, range.max_z))
                .collect(),
        });
    }

    /// Applies one decoded message. A `Hello` replaces the session and drops all held state; any other
    /// message before a `Hello`, or outside its bounds, is an error and changes nothing.
    pub fn apply(&mut self, message: &Message) -> Result<Applied, ProtocolError> {
        if let Message::Hello(hello) = message {
            *self = Self {
                session: Some((hello.clone(), SessionBounds::from_hello(hello))),
                ..Self::default()
            };
            return Ok(Applied::SessionStarted);
        }
        let (_, bounds) = self
            .session
            .as_ref()
            .ok_or_else(|| ProtocolError::OutOfBounds("no Hello yet".into()))?;
        bounds.check(message)?;
        Ok(match message {
            Message::SectionSnapshot(snapshot) => {
                if self
                    .sections
                    .get(&snapshot.pos)
                    .is_some_and(|held| held.revision >= snapshot.revision)
                {
                    return Ok(Applied::Stale);
                }
                let state = SectionState {
                    revision: snapshot.revision,
                    light_revision: snapshot.light_revision,
                    blocks: Box::new(std::array::from_fn(|cell| snapshot.blocks.get(cell))),
                    biomes: std::array::from_fn(|cell| snapshot.biomes.get(cell)),
                    sky_light: snapshot.sky_light.clone(),
                    block_light: snapshot.block_light.clone(),
                };
                self.sections.insert(snapshot.pos, state);
                self.resync.remove(&snapshot.pos);
                self.mark_dirty(snapshot.pos);
                self.evict();
                Applied::Changed
            }
            Message::BlockDelta(delta) => match self.sections.get_mut(&delta.pos) {
                Some(held) if held.revision == delta.base_revision => {
                    delta
                        .changes
                        .iter()
                        .for_each(|change| held.blocks[change.index as usize] = change.state);
                    held.revision = delta.revision;
                    self.mark_dirty(delta.pos);
                    Applied::Changed
                }
                Some(held) if held.revision >= delta.revision => Applied::Stale,
                _ => {
                    self.resync.insert(delta.pos);
                    Applied::NeedsResync
                }
            },
            _ => self.apply_other(message),
        })
    }

    fn apply_other(&mut self, message: &Message) -> Applied {
        match message {
            Message::LightUpdate(update) => match self.sections.get_mut(&update.pos) {
                Some(held) if held.light_revision < update.light_revision => {
                    held.light_revision = update.light_revision;
                    held.sky_light = update.sky_light.clone();
                    held.block_light = update.block_light.clone();
                    self.mark_dirty(update.pos);
                    Applied::Changed
                }
                Some(_) => Applied::Stale,
                // Light for a Section with no blocks yet: the snapshot that follows carries its own light.
                None => Applied::Ignored,
            },
            Message::ChunkLifecycle(lifecycle) => {
                let column = (lifecycle.dimension, lifecycle.x, lifecycle.z);
                self.columns.insert(column, lifecycle.state);
                if lifecycle.state != ChunkState::Hot {
                    // Unloaded and unavailable columns keep no terrain; they read as unknown, never as air.
                    let removed: Vec<SectionPos> = self
                        .sections
                        .keys()
                        .filter(|pos| (pos.dimension, pos.x, pos.z) == column)
                        .copied()
                        .collect();
                    removed.into_iter().for_each(|pos| {
                        self.sections.remove(&pos);
                        self.resync.remove(&pos);
                        self.mark_dirty(pos);
                    });
                }
                Applied::Changed
            }
            _ => Applied::Ignored,
        }
    }

    pub fn section(&self, pos: &SectionPos) -> Option<&SectionState> {
        self.sections.get(pos)
    }

    pub fn section_count(&self) -> usize {
        self.sections.len()
    }

    /// Every Section held, for a renderer that starts after state has already arrived.
    pub fn held_sections(&self) -> Vec<SectionPos> {
        self.sections.keys().copied().collect()
    }

    pub fn column(&self, dimension: u16, x: i32, z: i32) -> Option<ChunkState> {
        self.columns.get(&(dimension, x, z)).copied()
    }

    /// Sections whose mesh may be out of date, cleared by this call. The scheduler orders them.
    pub fn take_dirty(&mut self) -> Vec<SectionPos> {
        self.dirty.drain().collect()
    }

    /// Sections whose held base no longer matches the producer, cleared by this call; ask for snapshots.
    pub fn take_resync(&mut self) -> Vec<SectionPos> {
        self.resync.drain().collect()
    }

    /// The block at world position `(x, y, z)` of `dimension`.
    pub fn block(&self, dimension: u16, x: i32, y: i32, z: i32) -> BlockLookup {
        let Some((_, bounds)) = &self.session else {
            return BlockLookup::Unknown;
        };
        let Some(section_ys) = bounds.section_ys.get(dimension as usize) else {
            return BlockLookup::Unknown;
        };
        let pos = SectionPos {
            dimension,
            x: x.div_euclid(16),
            y: y.div_euclid(16),
            z: z.div_euclid(16),
        };
        if !section_ys.contains(&pos.y) {
            return BlockLookup::OutsideWorld;
        }
        match self.sections.get(&pos) {
            None => BlockLookup::Unknown,
            Some(held) => BlockLookup::State(
                held.blocks[cell_index(
                    x.rem_euclid(16) as usize,
                    y.rem_euclid(16) as usize,
                    z.rem_euclid(16) as usize,
                )],
            ),
        }
    }

    /// Drops held Sections back under the budget: what the view no longer covers first, then the farthest from
    /// it, so a long walk keeps the terrain under the camera. A dropped Section is not air - it reads as unknown
    /// until a snapshot returns, and its mesh is rebuilt as empty.
    ///
    /// Room is made in one batch rather than one Section at a time: sorting every held Section on every snapshot
    /// past the budget would cost more than the eviction saves.
    fn evict(&mut self) {
        if self.sections.len() <= SECTION_BUDGET {
            return;
        }
        let target = SECTION_BUDGET - SECTION_BUDGET / 8;
        let excess = self.sections.len() - target;
        let mut by_relevance: Vec<((bool, i64), SectionPos)> = self
            .sections
            .keys()
            .map(|pos| {
                let viewed = self.view.as_ref().is_some_and(|view| view.contains(pos));
                let distance = self.view.as_ref().map_or(0, |view| view.distance(pos));
                ((!viewed, distance), *pos)
            })
            .collect();
        // Most wanted first; the tie-break keeps the choice stable when nothing distinguishes two Sections.
        by_relevance.sort_unstable_by_key(|(relevance, pos)| {
            (*relevance, pos.dimension, pos.x, pos.y, pos.z)
        });
        by_relevance.reverse();
        for (_, pos) in by_relevance.into_iter().take(excess) {
            self.sections.remove(&pos);
            self.resync.remove(&pos);
            self.mark_dirty(pos);
        }
    }

    /// Marks `pos` and its 26 neighbours for remeshing; only positions inside the build range count.
    fn mark_dirty(&mut self, pos: SectionPos) {
        let Some((_, bounds)) = &self.session else {
            return;
        };
        let section_ys = bounds.section_ys[pos.dimension as usize].clone();
        for dx in -1..=1 {
            for dy in -1..=1 {
                for dz in -1..=1 {
                    let neighbour = SectionPos {
                        dimension: pos.dimension,
                        x: pos.x.wrapping_add(dx),
                        y: pos.y + dy,
                        z: pos.z.wrapping_add(dz),
                    };
                    if section_ys.contains(&neighbour.y) {
                        self.dirty.insert(neighbour);
                    }
                }
            }
        }
    }
}
