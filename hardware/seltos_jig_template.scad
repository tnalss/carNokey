// ============================================================================
// 2020 기아 셀토스 스마트키 (KFOB_3G V1.2 / SP2 5B_D) 포고핀 샌드위치 지그
//
// ※ 현재 치수는 앞면 CR2032 배터리(표준 지름 20.0mm)를 기준으로 사진 역산한
//    근사치입니다. 실제 3D 출력(PETG/ABS/ASA 필수, PLA 금지!) 전에 버니어
//    캘리퍼스로 PCB 외곽과 각 접점 좌표를 한 번 실측해 미세 보정하세요.
//
// 사용법 (OpenSCAD):
//   - F5: 빠른 프리뷰 / F6: 정밀 렌더링 / F7: STL 내보내기
//   - part = "assembled" : 아랫판 + 셀토스 PCB + 포고핀 + 윗판 조립 프리뷰
//   - part = "both"      : 출력용 나란히 배치
//   - part = "bottom"    : 아랫판 단독 STL 출력용
//   - part = "top"       : 윗판 단독 STL 출력용
//
// 좌표계:
//   - 뒷면(부품/스위치 면)을 위로 보았을 때, PCB 왼쪽 하단 모서리 = (0, 0)
//   - X축: 왼쪽 → 오른쪽(SW1~SW4 측면 스위치 방향)
//   - Y축: 하단 → 상단(ANT1 코일 방향)
// ============================================================================

part = "assembled"; // "assembled" | "both" | "bottom" | "top"
$fn = 40;

// -------------------- [1] 사진 역산 실측 근사 변수 --------------------
pcb_w = 25.0;              // PCB 가로(mm) - CR2032=20.0mm 역산
pcb_h = 45.0;              // PCB 세로(mm) - CR2032=20.0mm 역산
pcb_t = 1.2;               // PCB 두께(mm) - 일반 스마트키 표준 근사치
pcb_clearance = 0.25;      // 끼움 공차(mm)

// 우측 상단 모따기(빗면): (18.0, 45.0) -> (25.0, 31.0)
chamfer_x = 18.0;
chamfer_y = 31.0;

// SW2(UNLOCK) 좌측 관통 정렬 홀 (지그 기둥용)
use_mount_hole = true;
mount_hole_xy = [20.1, 22.0];
mount_hole_d  = 2.35;      // 실제 홀 ~2.6mm 대비 끼움 여유

// 포고핀 접점 근사 좌표 (납땜 패드 기준, 출력 전 멀티미터 위치와 미세 대조!)
pogo_lock   = [20.8, 35.8]; // SW1 (LOCK) 안쪽 패드
pogo_unlock = [23.0, 26.2]; // SW2 (UNLOCK) 안쪽 패드
pogo_ign    = [15.2, 26.5]; // SW5 (원격시동 HOLD) 모서리 패드 (버튼 중심 약 [13.4, 28.0])
use_trunk_pogo = true;
pogo_trunk  = [22.6, 14.9]; // SW3 (TRUNK, 선택) 안쪽 패드

// 상단 ANT1 (722A H991) 3축 안테나 회피 영역 (볼트/금속 배치 금지)
ant1_keepout_y = 31.0;

// -------------------- [2] 포고핀 및 기구 변수 --------------------
pogo_socket_d = 1.48;      // R75-2S 소켓 외경 ~1.32mm + 출력 공차
wall = 4.0;                // 외벽 두께
base_t = 3.0;              // 아랫판 바닥 두께
battery_cavity_h = 4.8;    // CR2032 더미 배터리 + 하단 부품 여유 공간
top_plate_t = 7.0;         // 포고핀 소켓 수직 고정용 윗판 두께
pcb_top_gap = 4.0;         // PCB 윗면 ~ 윗판 아랫면 간격 (포고핀 압축량 고려)
wire_slot_w = 5.0;         // 더미 배터리 전선 배출 홈 폭

// 체결 볼트 (M2.5) - ANT1 회피 영역 아래쪽(y=6, y=26) 좌우 플랜지에 배치
bolt_d = 2.8;
bolt_head_d = 5.2;
bolt_head_h = 2.4;

flange_x = 4.5;
outer_w = pcb_w + (wall + flange_x) * 2;
outer_h = pcb_h + wall * 2;

pcb_off_x = wall + flange_x;
pcb_off_y = wall;

bolt_positions = [
    [wall * 0.5 + 1.2, wall + 6.0],
    [outer_w - wall * 0.5 - 1.2, wall + 6.0],
    [wall * 0.5 + 1.2, wall + 26.0],
    [outer_w - wall * 0.5 - 1.2, wall + 26.0]
];

// -------------------- [3] 공통 2D 프로파일 --------------------
module pcb_profile_2d(grow = 0) {
    offset(r = grow)
        polygon(points = [
            [0, 0],
            [pcb_w, 0],
            [pcb_w, chamfer_y],
            [chamfer_x, pcb_h],
            [0, pcb_h]
        ]);
}

module rounded_rect_plate(w, h, t, r = 3.0) {
    linear_extrude(height = t)
        offset(r = r) offset(r = -r)
            square([w, h]);
}

// -------------------- [4] 지그 아랫판 / 윗판 --------------------
module bottom_jig() {
    total_h = base_t + battery_cavity_h + pcb_t + 0.6;
    difference() {
        rounded_rect_plate(outer_w, outer_h, total_h);

        // CR2032 더미 배터리 및 PCB 하단 부품 공간
        translate([pcb_off_x, pcb_off_y, base_t])
            linear_extrude(height = total_h)
                pcb_profile_2d(-1.8);

        // PCB 외곽 안착 단턱 (우측 상단 빗면 반영)
        translate([pcb_off_x, pcb_off_y, base_t + battery_cavity_h])
            linear_extrude(height = total_h)
                pcb_profile_2d(pcb_clearance);

        // 하단 더미 배터리 전선 배출 홈
        translate([pcb_off_x + (pcb_w - wire_slot_w) * 0.5, -1, base_t])
            cube([wire_slot_w, wall + 4.0, battery_cavity_h + pcb_t + 1.0]);

        // ANT1 상단 간섭 최소화 창 (공기층 확보)
        translate([pcb_off_x + 2.5, pcb_off_y + ant1_keepout_y, -1])
            cube([pcb_w - 8.5, pcb_h - ant1_keepout_y - 2.0, base_t + 2.0]);

        // M2.5 볼트 관통 홀
        for (p = bolt_positions) {
            translate([p[0], p[1], -1])
                cylinder(d = bolt_d, h = total_h + 2);
        }
    }

    // PCB 정렬 기둥 (SW2 좌측 관통 홀)
    if (use_mount_hole) {
        translate([pcb_off_x + mount_hole_xy[0], pcb_off_y + mount_hole_xy[1], base_t + battery_cavity_h - 0.5])
            cylinder(d = mount_hole_d, h = pcb_t + 1.6);
    }
}

module pogo_hole(xy) {
    translate([pcb_off_x + xy[0], pcb_off_y + xy[1], -pcb_top_gap - 1])
        cylinder(d = pogo_socket_d, h = top_plate_t + pcb_top_gap + 2);
}

module top_jig() {
    difference() {
        union() {
            rounded_rect_plate(outer_w, outer_h, top_plate_t);
            // 볼트 체결 스탠드오프 (ANT1 회피 영역 아래쪽만 배치)
            for (p = bolt_positions) {
                translate([p[0], p[1], -pcb_top_gap])
                    cylinder(d = 6.2, h = pcb_top_gap);
            }
        }

        // 포고핀 소켓(R75-2S) 관통 홀
        pogo_hole(pogo_lock);
        pogo_hole(pogo_unlock);
        pogo_hole(pogo_ign);
        if (use_trunk_pogo) {
            pogo_hole(pogo_trunk);
        }

        // 상단 ANT1 여유창
        translate([pcb_off_x + 2.5, pcb_off_y + ant1_keepout_y, -1])
            cube([pcb_w - 8.5, pcb_h - ant1_keepout_y - 2.0, top_plate_t + 2.0]);

        // M2.5 볼트 홀 + 머리 침두부
        for (p = bolt_positions) {
            translate([p[0], p[1], -pcb_top_gap - 1])
                cylinder(d = bolt_d, h = top_plate_t + pcb_top_gap + 2);
            translate([p[0], p[1], top_plate_t - bolt_head_h])
                cylinder(d = bolt_head_d, h = bolt_head_h + 1);
        }
    }
}

// -------------------- [5] 조립 프리뷰용 시각화 모델 --------------------
module pcb_visual() {
    color([0.1, 0.52, 0.22, 0.95])
    difference() {
        linear_extrude(height = pcb_t) pcb_profile_2d(0);
        if (use_mount_hole) {
            translate([mount_hole_xy[0], mount_hole_xy[1], -1])
                cylinder(d = 2.6, h = pcb_t + 2);
        }
    }
    // SW5 (IGN) 흰색 스위치 시각화
    color([0.92, 0.92, 0.88])
        translate([13.4 - 1.7, 28.0 - 1.7, pcb_t])
            cube([3.4, 3.4, 1.5]);
}

module pogo_pin_visual(xy) {
    color([0.92, 0.75, 0.2])
        translate([pcb_off_x + xy[0], pcb_off_y + xy[1], base_t + battery_cavity_h + pcb_t])
            cylinder(d = 1.02, h = pcb_top_gap + top_plate_t + 2.5);
}

// -------------------- [6] 출력 배치 --------------------
if (part == "bottom") {
    bottom_jig();
} else if (part == "top") {
    translate([0, 0, pcb_top_gap]) top_jig();
} else if (part == "assembled") {
    color([0.22, 0.26, 0.32, 0.9]) bottom_jig();
    translate([pcb_off_x, pcb_off_y, base_t + battery_cavity_h]) pcb_visual();
    // 분해 보기 느낌으로 윗판을 살짝 띄워서 배치
    translate([0, 0, base_t + battery_cavity_h + pcb_t + pcb_top_gap + 6.0])
        color([0.35, 0.45, 0.58, 0.55]) top_jig();
    pogo_pin_visual(pogo_lock);
    pogo_pin_visual(pogo_unlock);
    pogo_pin_visual(pogo_ign);
    if (use_trunk_pogo) pogo_pin_visual(pogo_trunk);
} else {
    bottom_jig();
    translate([outer_w + 10.0, 0, pcb_top_gap]) top_jig();
}
