//! Block state → variant → vertices, on real models: a blockstate's `y` turn and an element's own
//! `rotation` both have to reach the mesh, and a `facing` property has to pick the variant that
//! carries them.
//!
//! The case these are written around is the wall torch: `wall_torch[facing=north]` is
//! `{"model": "block/wall_torch", "y": 270}`, and the model itself leans 22.5° about `z` through its
//! element `rotation`. Losing either half draws a torch that stands upright against the wall.

#![recursion_limit = "512"]

use std::io::Write;
use std::path::Path;
use std::sync::Arc;

use glam::Vec3;
use viewer_web::assets::AssetPack;
use viewer_web::dictionary::Dictionary;
use viewer_web::render::TerrainRenderer;
use wgpu_mc::mc::BlockManager;
use wgpu_mc::mc::block::{ChunkBlockState, ModelMesh};
use wgpu_mc::wgpu;

fn block_on<F: std::future::Future>(future: F) -> F::Output {
    use std::task::{Context, Poll, Wake, Waker};
    struct Thread(std::thread::Thread);
    impl Wake for Thread {
        fn wake(self: Arc<Self>) {
            self.0.unpark();
        }
    }
    let waker = Waker::from(Arc::new(Thread(std::thread::current())));
    let mut context = Context::from_waker(&waker);
    let mut future = std::pin::pin!(future);
    loop {
        match future.as_mut().poll(&mut context) {
            Poll::Ready(output) => return output,
            Poll::Pending => std::thread::park(),
        }
    }
}

fn gpu() -> Option<Arc<wgpu_mc::Gpu>> {
    let instance = wgpu::Instance::new(wgpu::InstanceDescriptor {
        backends: wgpu::Backends::all(),
        ..wgpu::InstanceDescriptor::new_without_display_handle()
    });
    let adapter =
        block_on(instance.request_adapter(&wgpu::RequestAdapterOptions::default())).ok()?;
    let (device, queue) = block_on(adapter.request_device(&wgpu::DeviceDescriptor {
        label: Some("model resolution test"),
        required_limits: wgpu::Limits::downlevel_defaults(),
        ..Default::default()
    }))
    .ok()?;
    Some(Arc::new(wgpu_mc::Gpu {
        instance,
        adapter,
        surface: parking_lot::Mutex::new(None),
        device,
        queue,
        pipeline_cache: None,
    }))
}

/// The files of `resources/assets/minecraft` the pack carries, zipped as the gateway serves them.
///
/// `ARGOS_ASSET_PACK` points the run at a pack the gateway actually serves - a generated 1.21.11
/// `assets.zip` - which is how the shipped models are checked: the vendored example assets are a
/// different game version, and a model that bakes correctly there need not be the one that ships.
fn asset_pack() -> AssetPack {
    if let Some(path) = std::env::var_os("ARGOS_ASSET_PACK") {
        let bytes = std::fs::read(&path).expect("the pack ARGOS_ASSET_PACK names");
        return AssetPack::unpack(&bytes).expect("the pack ARGOS_ASSET_PACK names is a zip");
    }

    let root = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../resources/assets/minecraft");
    let mut writer = zip::ZipWriter::new(std::io::Cursor::new(Vec::new()));
    let options = zip::write::SimpleFileOptions::default()
        .compression_method(zip::CompressionMethod::Deflated);
    for directory in [
        "blockstates",
        "models/block",
        "textures/block",
        "textures/colormap",
    ] {
        for entry in std::fs::read_dir(root.join(directory)).unwrap() {
            let path = entry.unwrap().path();
            if path.is_file() {
                let name = format!(
                    "assets/minecraft/{directory}/{}",
                    path.file_name().unwrap().to_string_lossy()
                );
                writer.start_file(name, options).unwrap();
                writer.write_all(&std::fs::read(&path).unwrap()).unwrap();
            }
        }
    }
    AssetPack::unpack(&writer.finish().unwrap().into_inner()).unwrap()
}

/// Air, the standing torch, and the four `facing` variants of the wall torch: state IDs 0..5.
const DICTIONARY: &str = r#"{"format":1,"game_version":"1.21.11",
  "block_states":[
    ["minecraft:air",{}],
    ["minecraft:torch",{}],
    ["minecraft:wall_torch",{"facing":"north"}],
    ["minecraft:wall_torch",{"facing":"east"}],
    ["minecraft:wall_torch",{"facing":"south"}],
    ["minecraft:wall_torch",{"facing":"west"}]],
  "blocks":{"minecraft:air":0,"minecraft:torch":1,"minecraft:wall_torch":2},
  "biomes":[{"id":"minecraft:plains","temperature":0.8,"downfall":0.4}]}"#;

/// The mesh the state table resolves a dictionary state to, through the same path the Section baker
/// takes: state ID → `ChunkBlockState` → the variant the state's properties select.
fn mesh_of(terrain: &TerrainRenderer, manager: &BlockManager, state_id: u32) -> Arc<ModelMesh> {
    let ChunkBlockState::State(key) = terrain.table.states[state_id as usize] else {
        panic!("state {state_id} has no model");
    };
    let block = &manager.blocks.get_index(key.block as usize).unwrap().1;
    block
        .get_model(key.augment, 0)
        .expect("the variant the state selected is baked")
}

/// The average of a set of faces' four corners.
fn faces_centroid<'a>(
    faces: impl Iterator<Item = &'a wgpu_mc::mc::block::BlockModelFace>,
) -> Option<Vec3> {
    let mut sum = Vec3::ZERO;
    let mut count = 0.0;
    for face in faces {
        for vertex in &face.vertices {
            sum += vertex.position;
            count += 1.0;
        }
    }
    (count > 0.0).then(|| sum / count)
}

/// How far the mesh's horizontal position drifts per block of height: the tangent of its lean.
///
/// Taken from the model's own `up` and `down` faces rather than fitted through every vertex, because
/// a model with a wide flat part - a torch's glow plane is 16 units across - biases a regression
/// towards "no lean" whatever the tilt is. The two faces of one element are the same shape at two
/// heights, so their centroids differ by exactly `tan(angle) * height`, across the whole width or not.
///
/// They are recognised by their normal rather than by the bucket they landed in: a tilted model's
/// faces are off the block's planes, so they are all in `any` - the buckets are about the cube.
fn tilt(mesh: &ModelMesh) -> (f32, f32) {
    let faces = || {
        mesh.north
            .iter()
            .chain(&mesh.south)
            .chain(&mesh.west)
            .chain(&mesh.east)
            .chain(&mesh.up)
            .chain(&mesh.down)
            .chain(&mesh.any)
    };

    let up = faces_centroid(faces().filter(|face| face.normal.y > 0.9)).expect("an up face");
    let down = faces_centroid(faces().filter(|face| face.normal.y < -0.9)).expect("a down face");

    let height = up.y - down.y;
    assert!(height.abs() > 0.1, "the model is too flat to have a lean");
    ((up.x - down.x) / height, (up.z - down.z) / height)
}

#[test]
fn a_wall_torch_leans_towards_the_wall_its_facing_names() {
    let Some(gpu) = gpu() else {
        eprintln!("no wgpu adapter on this machine; skipping the model test");
        return;
    };
    let dictionary = Dictionary::parse(DICTIONARY.as_bytes()).unwrap();
    let terrain = TerrainRenderer::new(
        gpu,
        Arc::new(asset_pack()),
        &dictionary,
        (64, 64),
        "rgba8unorm",
        1,
    )
    .unwrap();
    assert_eq!(terrain.table.unmodelled, 1, "only air has no model");

    let manager = terrain.wm.mc.block_manager.read();

    // The standing torch is the reference for "upright": it does not lean at all.
    let standing = mesh_of(&terrain, &manager, 1);
    let (x, z) = tilt(&standing);
    assert!(
        x.abs() < 0.05 && z.abs() < 0.05,
        "a standing torch should not lean, but it tilts ({x}, {z})"
    );

    // The wall model leans by the 22.5° its element's `rotation` asks for, and the variant's `y`
    // turns that lean onto the side `facing` names.
    const LEAN: f32 = 0.414;
    for (state_id, facing, (want_x, want_z)) in [
        (2u32, "north", (0.0, -LEAN)),
        (3, "east", (LEAN, 0.0)),
        (4, "south", (0.0, LEAN)),
        (5, "west", (-LEAN, 0.0)),
    ] {
        let mesh = mesh_of(&terrain, &manager, state_id);
        let (x, z) = tilt(&mesh);

        assert!(
            (x - want_x).abs() < 0.06 && (z - want_z).abs() < 0.06,
            "facing={facing}: the torch should tilt ({want_x}, {want_z}), but it tilts ({x}, {z})"
        );
    }
}

/// The four `facing` values have to resolve to four different variants - a table that answers every
/// state with the first variant would pass a picture test on the wall it happens to point at.
#[test]
fn each_facing_picks_its_own_variant() {
    let Some(gpu) = gpu() else {
        eprintln!("no wgpu adapter on this machine; skipping the model test");
        return;
    };
    let dictionary = Dictionary::parse(DICTIONARY.as_bytes()).unwrap();
    let terrain = TerrainRenderer::new(
        gpu,
        Arc::new(asset_pack()),
        &dictionary,
        (64, 64),
        "rgba8unorm",
        1,
    )
    .unwrap();

    let augments: Vec<u16> = (2..=5)
        .map(|state_id| match terrain.table.states[state_id as usize] {
            ChunkBlockState::State(key) => key.augment,
            ChunkBlockState::Air => panic!("state {state_id} resolved to air"),
        })
        .collect();

    let mut sorted = augments.clone();
    sorted.sort_unstable();
    sorted.dedup();
    assert_eq!(
        sorted.len(),
        4,
        "the four facings are four variants, not one: {augments:?}"
    );
}
