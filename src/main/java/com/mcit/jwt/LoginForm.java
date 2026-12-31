package com.mcit.jwt;

import jakarta.validation.constraints.Size;

//the below is a pojo class, but with record it become brief, immutable and auto-generated methods
public record LoginForm(@Size(max = 1024) String identifier, @Size(max = 65536) String password) { }