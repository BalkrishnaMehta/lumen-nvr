#[derive(Debug, PartialEq, Eq)]
pub struct Tile {
    pub x: i32,
    pub y: i32,
    pub width: i32,
    pub height: i32,
}

pub fn grid(count: usize, width: i32, height: i32) -> Vec<Tile> {
    if count == 0 {
        return Vec::new();
    }
    let columns = (1..=count).find(|number| number * number >= count).unwrap();
    let rows = count.div_ceil(columns);
    (0..count)
        .map(|index| {
            let column = (index % columns) as i32;
            let row = (index / columns) as i32;
            let x = column * width / columns as i32;
            let y = row * height / rows as i32;
            let right = (column + 1) * width / columns as i32;
            let bottom = (row + 1) * height / rows as i32;
            Tile {
                x,
                y,
                width: right - x,
                height: bottom - y,
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn four_cameras_fill_a_two_by_two_grid() {
        let tiles = grid(4, 1280, 720);
        assert_eq!(tiles.len(), 4);
        assert_eq!(
            tiles[3],
            Tile {
                x: 640,
                y: 360,
                width: 640,
                height: 360
            }
        );
    }

    #[test]
    fn uneven_dimensions_cover_the_last_column_and_row() {
        let tiles = grid(5, 1280, 721);
        let third = &tiles[2];
        let fifth = &tiles[4];
        assert_eq!(third.x + third.width, 1280);
        assert_eq!(fifth.y + fifth.height, 721);
    }
}
