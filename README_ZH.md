# 阿尔戈斯计划

[English](README.md) | **简体中文**

## 综述

*项目名字 Argos Panoptes 来源于希腊神话中的百眼巨人，象征对服务器存档进行永远的监视~~视奸~~*

这是一个基于 WebGPU 的 Minecraft 存档网页展示器，`wgpu`部分由 Rust 交叉编译到 WASM32 实现，旨在实现高性能的网页端大规模存档地形/建筑的渲染。当前仅支持 1.21.11 版本。

原本为 MineLZU 复原项目设计，但其实只要是个存档就能使用，模组方块的渲染未经测试。

处于早期开发中，目前只实现了基本的网页端渲染地形，更多功能将在遥远的未来逐步加入。

## 项目架构

请看[**这里**](docs/architecture.md).

## 贡献指南

请看[**这里**](CONTRIBUTING_ZH.md)

## 许可证

本项目的大多数子模块都是以 AGPL-3.0 为协议，下面这些是例外：

- 子模块`wgpu-mc`是以 Mozilla Public License 2.0 协议分发的, [详细信息](wgpu-mc/LICENSE)。
- 子模块`minecraft-protocol`是以 MIT License 协议分发的, [详细信息](minecraft-protocol/LICENSE)。
