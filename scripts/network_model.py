"""Multi-gateway throughput model of the LatinIoT 2027 paper, from per-subset coverage areas.

Input: ``subset_areas_<hash>.csv`` written by constellation-toolkit >= 1.2.9. Column ``t_ms`` is the time
since the coverage start date; every other column is the area [m^2] of Omega intersected with the
footprints of one satellite subset (key "0", "1-3", ...). The header ends with ``roi_m2=<area>``.

Outputs, per time step (all normalised to frames per ToA):
  s_gw   aggregate gateway-level throughput, Eq. (8): sum_i g mu A_i exp(-2/n g mu A_i)
  s_net  network-level throughput, Eq. (7): inclusion-exclusion over all non-empty subsets G*,
         S^{G*} = g mu A(I_G*) exp(-2/n g mu A(U_G*)), with A(U_G*) obtained by inclusion-exclusion
  s_atleastk  the formula of scripts/lora_model.get_tput: sum_k g mu A_{>=k} exp(-2/n g mu A_{>=k}),
         where A_{>=k} is the area covered by at least k satellites (coverage_<hash>.csv columns)
  offered g mu A(union of all footprints) and gw_offered g mu sum_i A_i

The traffic rate follows Section II-A of the paper: g = lambda / (1 + lambda * eps), with lambda in
frames per ToA and eps = 1/DC.
"""
from itertools import combinations
import numpy as np
import pandas as pd


def g_paper(lam_per_toa=5.0, dc=0.01):
    eps = 1.0 / dc
    return lam_per_toa / (1.0 + lam_per_toa * eps)


def read_subset_areas(path):
    with open(path) as f:
        header = f.readline().strip().split(",")
    roi = float(header[-1].split("=")[1])
    keys = header[1:-1]
    data = pd.read_csv(path, header=None, skiprows=1).values
    t_ms = data[:, 0]
    areas = {tuple(int(x) for x in k.split("-")): data[:, j + 1] for j, k in enumerate(keys)}
    return t_ms, areas, roi


def union_areas(areas):
    """A(U_G*) for every subset G*, by inclusion-exclusion over its non-empty sub-subsets."""
    out = {}
    for s in areas:
        tot = np.zeros_like(areas[s])
        for r in range(1, len(s) + 1):
            for sub in combinations(s, r):
                tot += (-1) ** (r - 1) * areas[sub]
        out[s] = tot
    return out


def throughput(areas, unions, n_eds, roi, g, n_ch=1):
    mu = n_eds / roi
    sats = sorted({i for s in areas for i in s})
    s_gw = sum(g * mu * areas[(i,)] * np.exp(-2.0 / n_ch * g * mu * areas[(i,)]) for i in sats)
    s_net = np.zeros_like(s_gw)
    for s, a in areas.items():
        s_net += (-1) ** (len(s) - 1) * g * mu * a * np.exp(-2.0 / n_ch * g * mu * unions[s])
    full = tuple(sats)
    offered = g * mu * unions[full] if full in unions else None
    gw_offered = sum(g * mu * areas[(i,)] for i in sats)
    return s_gw, s_net, offered, gw_offered


def at_least_k_areas(areas):
    """A_{>=k}: area covered by at least k satellites, from the subset intersection areas."""
    sats = sorted({i for s in areas for i in s})
    K = len(sats)
    # exactly-m areas via inclusion-exclusion: E_m = sum_{j>=m} (-1)^{j-m} C(j,m) S_j, S_j = sum_{|s|=j} A(s)
    from math import comb
    S = {j: sum(areas[s] for s in areas if len(s) == j) for j in range(1, K + 1)}
    E = {m: sum((-1) ** (j - m) * comb(j, m) * S[j] for j in range(m, K + 1)) for m in range(1, K + 1)}
    return {k: sum(E[m] for m in range(k, K + 1)) for k in range(1, K + 1)}


def throughput_at_least_k(areas, n_eds, roi, g, n_ch=1):
    mu = n_eds / roi
    ak = at_least_k_areas(areas)
    return sum(g * mu * a * np.exp(-2.0 / n_ch * g * mu * a) for a in ak.values())
